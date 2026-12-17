
#include"LuaInterpreter.h"

#include<assert.h>
#include<ctime>
#include"lua.hpp"
#include "my_log.h"
#include "lua_context.h"

LuaInterpreter::LuaInterpreter(std::shared_ptr<LuaStateFactory> factory)
    :workerRunning_(false),
    luaFactory_(factory),
    luaState_(nullptr),
      codeType_(nullptr),
      executeMode_(kNone),
      callback_(nullptr),
      state_(ALEState::kIdle),
      destroy_(false)
{
    signalEvent_.setPauseCallback([this](bool paused) {
        setStateAndNotify(paused ? ALEState::kPaused : ALEState::kRunning);
    });
}

void LuaInterpreter::quit() {
    {
        auto locker = signalEvent_.locker();
        signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
        signalEvent_.add(SignalEvent::kQuit);
        signalEvent_.notify();
    }
    installControlHook();
}


class MyObserver:public LuaInterpreter::Observer{
    std::mutex mutex_;
    std::condition_variable condition_;
    std::atomic<ALEState> state_;
public:
    void onStateChange(ALEState state) override {
        state_.store(state);

    }
    ALEState wait(int seconds = 0){
        std::unique_lock<std::mutex> locker(mutex_);

        return state_;
    }
};

void LuaInterpreter::onReleaseAllResource() {
    if(luaFactory_ && luaState_){
        luaFactory_->release(luaState_);
    }
    {
        std::unique_lock<std::shared_mutex> locker(observersMutex_);
        observers_.clear();
    }
    codeProviders_.clear();
    resourceProviders_.clear();
    luaFactory_.reset();
    initializeLuaThreadCallback_ = nullptr;
    releaseLuaThreadCallback_ = nullptr;
    code_.clear();
    bootstrapCode_.clear();
    codeType_ = nullptr;
    executeMode_ = kNone;
    callback_ = nullptr;
    errorCallback_ = nullptr;
}


void LuaInterpreter::destroy() {
    bool expected = false;
    if(!destroy_.compare_exchange_strong(expected,true))
        return;
    LOGD("LuaInterpreter destroy");
    std::mutex mutex;
    std::condition_variable condition;
    std::unique_lock<std::mutex> locker(mutex);
    workerStopCallback_ = [&condition](){
        condition.notify_all();
    };
    locker.unlock();
    while (workerRunning_){
        quit();
        locker.lock();
        condition.wait_for(locker,std::chrono::seconds(3),[this]{
            return !workerRunning_;
        });
        LOGD("LuaInterpreter wait for worker stop %d",workerRunning_.load());
    }
    onReleaseAllResource();
}


LuaInterpreter::~LuaInterpreter()
{
    destroy();
}


void LuaInterpreter::onInitializeLuaThread(std::function<void()> callback)
{
    initializeLuaThreadCallback_ = std::move(callback);
}

void LuaInterpreter::onReleaseLuaThreadBefore(std::function<void()> callback)
{
    releaseLuaThreadCallback_ = std::move(callback);
}



int LuaInterpreter::execute(const std::string &code, CodeMode codeType,
                            int executeMode, Callback callback, ErrorCallback errorCallback,
                            const std::string &bootstrapCode)
{
    {
        std::shared_lock<std::shared_mutex> locker(stateMutex_);
        if(state_ != ALEState::kIdle)
            return 1;
    }
    auto locker = signalEvent_.locker();
    if(signalEvent_.has(SignalEvent::kExecute))
        return 2;
    signalEvent_.add(SignalEvent::kExecute);
    code_ = code;
    bootstrapCode_ = bootstrapCode;
    if(codeType == CodeMode::kTextOrBinary)
        codeType_ = "bt";
    else if(codeType == CodeMode::kBinary)
        codeType_ = "b";
    else if(codeType == CodeMode::kText)
        codeType_ = "t";
    else
        codeType_ = "bt";
//    LOGE("lua interpreter now code type = %s\n",codeType_);
    executeMode_ = executeMode;
    callback_ = std::move(callback);
    errorCallback_ = std::move(errorCallback);
    bool expected = false;
    if(workerRunning_.compare_exchange_strong(expected,true))
    {
        std::thread t(&LuaInterpreter::loop,this);
        t.detach();
    }else{
        signalEvent_.notify();
    }
    return 0;
}

static int lErrorCallback(lua_State*L)
{
    auto luaMethod = (LuaInterpreter::ErrorCallback*)lua_touserdata(L,lua_upvalueindex(1));
    return (*luaMethod)(L);
}

void LuaInterpreter::loop()
{
    if(initializeLuaThreadCallback_)
        initializeLuaThreadCallback_();
    auto locker = signalEvent_.locker();
    while (true)
    {
        int signals = signalEvent_.wait(locker);
        if(signals & SignalEvent::kQuit) break;
        if(signals & SignalEvent::kAwake){
            signalEvent_.clean(SignalEvent::kAwake);
            continue;
        }
        if(signals & SignalEvent::kInterrupt)
        {
            signalEvent_.clean(SignalEvent::kInterrupt | SignalEvent::kPause | SignalEvent::kResume);
            continue;
        }
        if(signals == SignalEvent::kNon) continue;
        else if(not(signals & SignalEvent::kExecute)){
            if (signals & (SignalEvent::kPause | SignalEvent::kResume)) {
                signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
                continue;
            }
            LOGE("LuaInterpreter now signal %s",signalEvent_.toString().c_str());
            LOGE("LuaInterpreter unexpected signal %d",signals);
            signalEvent_.set(SignalEvent::kNon);
            continue;
        }
        signalEvent_.clean(SignalEvent::kExecute | SignalEvent::kPause | SignalEvent::kResume);
        locker.unlock();
        setStateAndNotify(ALEState::kRunning);
        if(luaState_ == nullptr)
        {
            resetLuaState();
        }else if(executeMode_ & kNewLua)
        {
            releaseLuaState();
            resetLuaState();
        }
        int luaTop = lua_gettop(luaState_);
        if(errorCallback_)
        {
            lua_pushlightuserdata(luaState_,&errorCallback_);
            lua_pushcclosure(luaState_,lErrorCallback,1);
        }
        LOGD("LuaInterpreter ready execute code");
        int errFuncIdx = errorCallback_ ? luaTop + 1 : 0;
        int r = LUA_OK;
        if (!bootstrapCode_.empty()) {
            r = luaL_loadbufferx(luaState_, bootstrapCode_.data(), bootstrapCode_.size(), "debug_bootstrap", "bt");
            if (r == LUA_OK) {
                r = lua_pcall(luaState_, 0, 0, errFuncIdx);
            }
        }
        if (r == LUA_OK) {
            r = luaL_loadbufferx(luaState_, code_.c_str(), code_.size(), "bootstrap", codeType_);
            LOGD("LuaInterpreter load buffer result = %d", r);
            if (r == LUA_OK) {
                r = lua_pcall(luaState_, 0, LUA_MULTRET, errFuncIdx);
                LOGD("LuaInterpreter call result = %d", r);
            }
        }
        if(r != LUA_OK){
            LOGD("LuaInterpreter error %s",lua_tostring(luaState_,-1));
        }
        restoreControlHook(luaState_);
        {
            auto sigLock = signalEvent_.locker();
            signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
        }
        if(LUA_TFUNCTION == lua_getglobal(luaState_,"OnStop")){
            lua_pcall(luaState_,0,0,errorCallback_?luaTop+1:0);
        }else{
            lua_pop(luaState_,1);
        }
        if(callback_)
        {
            LOGD("LuaInterpreter result callback");
            callback_(r,errorCallback_?luaTop+2:luaTop+1, luaState_);
        }
        lua_settop(luaState_,luaTop);
        if(!(executeMode_ & kRetainLua))
        {
            LOGD("LuaInterpreter release lua_state");
            releaseLuaState();
        }
        code_.clear();
        bootstrapCode_.clear();
        callback_ = nullptr;
        errorCallback_ = nullptr;
        LOGD("LuaInterpreter wait execute signal");
        {
            auto sigLock = signalEvent_.locker();
            signalEvent_.clean(SignalEvent::kInterrupt | SignalEvent::kPause | SignalEvent::kResume);
        }
        setStateAndNotify(ALEState::kIdle);
        locker.lock();
    }
    if(releaseLuaThreadCallback_)
        releaseLuaThreadCallback_();
    signalEvent_.clean(SignalEvent::kQuit);
    locker.unlock();
    std::function<void()> callback;
    {
        callback = std::move(workerStopCallback_);
    }
    workerRunning_ = false;
    if (callback) callback();
}


void LuaInterpreter::resetLuaState()
{
    lua_State*L = luaFactory_->create();
    auto context = toLuaContext(L);
    context->signalEvent = &signalEvent_;
    context->interpreter = this;
    {
        std::lock_guard<std::mutex> hlock(hookMutex_);
        luaState_ = L;
        hookInstalled_ = false;
        savedHook_ = nullptr;
        savedHookMask_ = 0;
        savedHookCount_ = 0;
    }
    injectMethod("sleep",lSleep);
    injectMethod("require",lRequire);
    injectMethod("loadfile",lLoadFile);
    injectMethod("loadresource",lLoadResource);
}

void LuaInterpreter::releaseLuaState()
{
    lua_State* toRelease = nullptr;
    {
        std::lock_guard<std::mutex> hlock(hookMutex_);
        toRelease = luaState_;
        luaState_ = nullptr;
        hookInstalled_ = false;
        savedHook_ = nullptr;
        savedHookMask_ = 0;
        savedHookCount_ = 0;
    }
    if(toRelease){
        luaFactory_->release(toRelease);
    }
}

void LuaInterpreter::setStateAndNotify(ALEState state) {
    {
        std::unique_lock<std::shared_mutex> stateLocker(stateMutex_);
        if (state_ == state) return;
        state_ = state;
    }
    notifyStateChange(state);
}

void LuaInterpreter::installControlHook() {
    std::lock_guard<std::mutex> hlock(hookMutex_);
    if (!luaState_ || hookInstalled_) return;
    lua_Hook cur = lua_gethook(luaState_);
    if (cur != controlHook) {
        savedHook_ = cur;
        savedHookMask_ = lua_gethookmask(luaState_);
        savedHookCount_ = lua_gethookcount(luaState_);
    }
    lua_sethook(luaState_, controlHook, savedHookMask_ | LUA_MASKCOUNT, 200);
    hookInstalled_ = true;
}

void LuaInterpreter::restoreControlHook(lua_State* L) {
    std::lock_guard<std::mutex> hlock(hookMutex_);
    if (!hookInstalled_ || !L) return;
    if (lua_gethook(L) == controlHook) {
        lua_sethook(L, savedHook_, savedHookMask_, savedHookCount_);
    }
    hookInstalled_ = false;
    savedHook_ = nullptr;
    savedHookMask_ = 0;
    savedHookCount_ = 0;
}

int LuaInterpreter::waitWhilePaused(std::unique_lock<std::mutex>& locker) {
    if (!signalEvent_.has(SignalEvent::kPause) ||
        signalEvent_.has(SignalEvent::kInterrupt) ||
        signalEvent_.has(SignalEvent::kQuit)) {
        return signalEvent_.currentSignals();
    }
    if (signalEvent_.has(SignalEvent::kResume)) {
        signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
        locker.unlock();
        setStateAndNotify(ALEState::kRunning);
        locker.lock();
        return signalEvent_.currentSignals();
    }
    locker.unlock();
    setStateAndNotify(ALEState::kPaused);
    locker.lock();
    while (signalEvent_.has(SignalEvent::kPause) &&
           !signalEvent_.has(SignalEvent::kResume) &&
           !signalEvent_.has(SignalEvent::kInterrupt) &&
           !signalEvent_.has(SignalEvent::kQuit)) {
        signalEvent_.waitRaw(locker);
    }
    int sigs = signalEvent_.currentSignals();
    signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
    if (!(sigs & (SignalEvent::kInterrupt | SignalEvent::kQuit))) {
        locker.unlock();
        setStateAndNotify(ALEState::kRunning);
        locker.lock();
    }
    return sigs;
}

void LuaInterpreter::controlHook(lua_State* L, lua_Debug* ar) {
    auto* context = toLuaContext(L);
    if (!context || !context->interpreter) return;
    auto* self = static_cast<LuaInterpreter*>(context->interpreter);
    lua_Hook origHook = nullptr;
    int origMask = 0;
    {
        std::lock_guard<std::mutex> hlock(self->hookMutex_);
        if (self->hookInstalled_) {
            origHook = self->savedHook_;
            origMask = self->savedHookMask_;
            int origCount = self->savedHookCount_;
            if (lua_gethook(L) == controlHook) {
                lua_sethook(L, origHook, origMask, origCount);
            }
            self->hookInstalled_ = false;
            self->savedHook_ = nullptr;
            self->savedHookMask_ = 0;
            self->savedHookCount_ = 0;
        }
    }
    bool shouldInterrupt = false;
    {
        auto locker = self->signalEvent_.locker();
        int sigs = self->signalEvent_.currentSignals();
        if (sigs & (SignalEvent::kQuit | SignalEvent::kInterrupt)) {
            shouldInterrupt = true;
        } else if (sigs & SignalEvent::kPause) {
            sigs = self->waitWhilePaused(locker);
            if (sigs & (SignalEvent::kQuit | SignalEvent::kInterrupt)) {
                shouldInterrupt = true;
            }
        }
    }
    if (shouldInterrupt) {
        lua_pushstring(L, "interrupt");
        lua_error(L);
        return;
    }
    if (origHook && ar && (origMask & (1 << ar->event))) {
        origHook(L, ar);
    }
}


void LuaInterpreter::interrupt()
{
    {
        auto locker = signalEvent_.locker();
        signalEvent_.clean(SignalEvent::kPause | SignalEvent::kResume);
        signalEvent_.add(SignalEvent::kInterrupt);
        signalEvent_.notify();
    }
    installControlHook();
}

ALEState LuaInterpreter::getState()
{
    std::shared_lock<std::shared_mutex> locker(stateMutex_);
    return state_;
}


int LuaInterpreter::lSleep(lua_State *L) {
    auto* self = (LuaInterpreter*)lua_touserdata(L, lua_upvalueindex(1));
    lua_Integer time = luaL_checkinteger(L,1);
    if (time < 0) time = 0;
    int signals = 0;
    {
        auto & signalEvent = self->signalEvent_;
        auto locker = signalEvent.locker();
        signals = signalEvent.wait_for(locker, (int)time);
    }
    self->restoreControlHook(L);
    if(signals & SignalEvent::kQuit || (signals & SignalEvent::kInterrupt)){
        lua_pushstring(L,"interrupt");
        lua_error(L);
    }
    return 0;
}

void LuaInterpreter::notifyStateChange(ALEState state) {
    std::vector<decltype(observers_.begin())> to_erase;
    {
        std::shared_lock<std::shared_mutex> locker(observersMutex_);
        for(auto it = observers_.begin();it!=observers_.end();it++){
            if(auto ptr = it->lock()){
                ptr->onStateChange(state);
            }else{
                to_erase.push_back(it);
            }
        }
    }
    if(!to_erase.empty()){
        std::unique_lock<std::shared_mutex> locker(observersMutex_);
        for(auto& it:to_erase){
            observers_.erase(it);
        }
    }
}

void LuaInterpreter::pause() {
    if (getState() != ALEState::kRunning) return;
    setStateAndNotify(ALEState::kPausing);
    {
        auto locker = signalEvent_.locker();
        signalEvent_.clean(SignalEvent::kResume);
        signalEvent_.add(SignalEvent::kPause);
        signalEvent_.notify();
    }
    installControlHook();
}

void LuaInterpreter::resume() {
    auto cur = getState();
    bool hadPause = false;
    {
        auto locker = signalEvent_.locker();
        if (signalEvent_.has(SignalEvent::kPause) || cur == ALEState::kPausing || cur == ALEState::kPaused) {
            hadPause = true;
            signalEvent_.add(SignalEvent::kResume);
            signalEvent_.notify();
        }
    }
    if (hadPause && (cur == ALEState::kPausing || cur == ALEState::kPaused)) {
        setStateAndNotify(ALEState::kResuming);
    }
}


void LuaInterpreter::attach(std::shared_ptr<Observer> observer, bool immediately) {
    std::unique_lock<std::shared_mutex> locker(observersMutex_);
    observers_.insert(observer);
    if(immediately){
        observer->onStateChange(getState());
    }
}

void LuaInterpreter::detach(std::shared_ptr<Observer> observer) {
    std::unique_lock<std::shared_mutex> locker(observersMutex_);
    observers_.erase(observer);
}

int LuaInterpreter::lRequire(struct lua_State *L) {
    auto* self = (LuaInterpreter*)lua_touserdata(L,lua_upvalueindex(1));
    const char* name = luaL_checkstring(L,1);
    auto context = toLuaContext(L);
    luaL_requiref(L,name,rawRequire,0);
    return 1;
}

int LuaInterpreter::lLoadFile(struct lua_State *L) {
    auto* self = (LuaInterpreter*)lua_touserdata(L,lua_upvalueindex(1));
    const char* name = luaL_checkstring(L,1);
    std::string code;
    std::set<std::shared_ptr<CodeProvider>> providers;
    {
        std::shared_lock<std::shared_mutex> locker(self->codeProvidersMutex_);
        providers = self->codeProviders_;
    }
    int type;
    int err = 0;
    for(auto& provider:providers){
        err = provider->loadFile(&self->signalEvent_,name,code,type);
        if(err == 0) {
            if (!code.empty())
                break;
        }else
            break;
    }
    if(err & SignalEvent::kInterrupt || err & SignalEvent::kQuit) {
        lua_pushstring(L, "interrupt");
    }else if(code.empty()){
        lua_pushfstring(L,"file '%s' not found",name);
    }else{
        int r;
        if(type == (int)CodeMode::kTextOrBinary){
            r =luaL_loadbufferx(L,code.c_str(),code.size(),name,"bt");
        }else{
            r =luaL_loadbufferx(L,code.c_str(),code.size(),name, type == (int)CodeMode::kText ? "t" : "b");
        }
        if(r == LUA_OK)
            return 1;
    }
    lua_error(L);
    return 0;
}

int LuaInterpreter::lLoadResource(struct lua_State *L) {
    auto* self = (LuaInterpreter*)lua_touserdata(L,lua_upvalueindex(1));
    const char* name = luaL_checkstring(L,1);
    std::string resource;
    int err = 0;
    std::set<std::shared_ptr<ResourceProvider>> providers;
    {
        std::shared_lock<std::shared_mutex> locker(self->resourceProvidersMutex_);
        providers = self->resourceProviders_;
    }

    for(auto& provider:providers){
        err = provider->loadResource(&self->signalEvent_,name,resource);
        if(err == 0){
            if(resource.empty())
                continue;
            lua_pushlstring(L,resource.c_str(),resource.size());
            return 1;
        }else
            break;
    }
    if(err & SignalEvent::kInterrupt || err & SignalEvent::kQuit){
        lua_pushstring(L,"interrupt");
    }else{
        lua_pushfstring(L,"resource '%s' not found",name);
    }
    lua_error(L);
    return 0;
}

void LuaInterpreter::injectMethod(const char *name, lua_CFunction func) {
    lua_pushlightuserdata(luaState_,this);
    lua_pushcclosure(luaState_,func,1);
    lua_setglobal(luaState_,name);
}



void LuaInterpreter::ensureHasSignal(int signal) {
    auto locker = signalEvent_.locker();
    if(signalEvent_.has(signal))
        return;
    signalEvent_.add(signal);
    signalEvent_.notify();
}

void LuaInterpreter::addCodeProvider(std::shared_ptr<CodeProvider> provider) {
    std::unique_lock<std::shared_mutex> locker(codeProvidersMutex_);
    codeProviders_.insert(provider);
}

void LuaInterpreter::removeCodeProvider(std::shared_ptr<CodeProvider> provider) {
    std::unique_lock<std::shared_mutex> locker(codeProvidersMutex_);
    codeProviders_.erase(provider);
}

void LuaInterpreter::addResourceProvider(std::shared_ptr<ResourceProvider> provider) {
    std::unique_lock<std::shared_mutex> locker(resourceProvidersMutex_);
    resourceProviders_.insert(provider);
}

void LuaInterpreter::removeResourceProvider(std::shared_ptr<ResourceProvider> provider) {
    std::unique_lock<std::shared_mutex> locker(resourceProvidersMutex_);
    resourceProviders_.erase(provider);
}

int LuaInterpreter::rawRequire(struct lua_State *L) {
    auto context= toLuaContext(L);
    auto self  = (LuaInterpreter*)context->interpreter;
    const char* name = luaL_checkstring(L,1);

    std::string code;
    std::set<std::shared_ptr<CodeProvider>> providers;
    {
        std::shared_lock<std::shared_mutex> locker(self->codeProvidersMutex_);
        providers = self->codeProviders_;
    }
    int type;
    int err = 0;
    for(auto& provider:providers){
        err = provider->loadModule(&self->signalEvent_,name,code,type);
        if(err == 0) {
            if(!code.empty())
                break;
        }else
            break;
    }
    if(err & SignalEvent::kInterrupt || err & SignalEvent::kQuit){
        lua_pushstring(L,"interrupt");
    }else if(code.empty()){
        lua_pushfstring(L,"module '%s' not found",name);
    }else{
        int r;
        if (type == (int)CodeMode::kTextOrBinary) {
            r = luaL_loadbufferx(L, code.c_str(), code.size(), name, "bt");
        } else {
            r = luaL_loadbufferx(L, code.c_str(), code.size(), name,
                                 type == (int)CodeMode::kText ? "t" : "b");
        }
        if (r == LUA_OK) {
            r = lua_pcall(L, 0, 1, 0);
        }
        if (r == LUA_OK) {
            return 1;
        }
    }
    lua_error(L);
    return 0;
}


int LuaInterpreter::SignalEvent::wait_for(std::unique_lock<std::mutex> &locker,
                                          int timeout) {
    int64_t remainingMs = timeout > 0 ? timeout : 0;
    while (true) {
        if (signals_ & (kQuit | kInterrupt)) {
            return signals_;
        }
        if (signals_ & kPause) {
            if (signals_ & kResume) {
                signals_ &= ~(kPause | kResume);
                if (pauseCallback_) {
                    auto cb = pauseCallback_;
                    locker.unlock();
                    cb(false);
                    locker.lock();
                }
                continue;
            }
            if (pauseCallback_) {
                auto cb = pauseCallback_;
                locker.unlock();
                cb(true);
                locker.lock();
            }
            while ((signals_ & kPause) && !(signals_ & (kResume | kInterrupt | kQuit))) {
                condVal_.wait(locker);
            }
            if (signals_ & (kQuit | kInterrupt)) {
                signals_ &= ~(kPause | kResume);
                return signals_;
            }
            if (signals_ & kResume) {
                signals_ &= ~(kPause | kResume);
                if (pauseCallback_) {
                    auto cb = pauseCallback_;
                    locker.unlock();
                    cb(false);
                    locker.lock();
                }
            }
            continue;
        }
        if (remainingMs <= 0) {
            return signals_;
        }
        auto before = std::chrono::steady_clock::now();
        condVal_.wait_for(locker, std::chrono::milliseconds(remainingMs), [this] {
            return (signals_ & (kQuit | kInterrupt | kPause)) != 0;
        });
        auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - before).count();
        if (elapsed > 0) {
            remainingMs -= elapsed;
        }
        if (remainingMs <= 0 && !(signals_ & kPause)) {
            return signals_;
        }
    }
}