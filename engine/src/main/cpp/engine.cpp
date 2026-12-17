
#include <chrono>
#include <string>
#include <cstring>
#include <strings.h>
#ifdef AUTOLUA_ENABLE_REMOTE
#include <hv/hv.h>
#include <hv/EventLoop.h>
#include "JsonRPCParser.h"
#endif

#include<lua.hpp>
#include <cJSON.h>
#include "engine.h"
#include "util.h"
#include "lua_context.h"
#include "my_log.h"
#include "Display.h"
#include "Json.h"
#include "LuaCrypto.h"
#include <jni.h>

#include "lua_vision.h"


extern "C"
JNIEXPORT jlong JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_createNative(JNIEnv *env, jobject thiz,jobject display,
                                                               jobject input,
                                                               jboolean isRoot) {
    auto service = new AutoLuaEngineService(env,thiz,display,input,isRoot);
    return (jlong)service;
}



extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_releaseNative(JNIEnv *env, jobject thiz,
                                                                jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    delete service;
}
extern "C"
JNIEXPORT jint JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_executeNative(JNIEnv *env, jobject thiz,
                                                                jlong ptr, jbyteArray script,
                                                                jint code_type, jint flags) {
    auto service = (AutoLuaEngineService*)ptr;
    const char* code = (const char*)env->GetByteArrayElements(script, nullptr);
    auto len = env->GetArrayLength(script);
    jint result = service->execute(code,len,code_type,flags);
    env->ReleaseByteArrayElements(script, (jbyte*)code, JNI_ABORT);
    return result;
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_interruptNative(JNIEnv *env, jobject thiz,
                                                                  jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    service->interrupt();
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_pauseNative(JNIEnv *env, jobject thiz,
                                                              jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    service->pause();
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_resumeNative(JNIEnv *env, jobject thiz,
                                                               jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    service->resume();
}

static void attachJavaThread(){
    JNIEnv *env;
    auto javaVM = GetJavaVM();
    if (javaVM->GetEnv((void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        javaVM->AttachCurrentThread(&env, NULL);
    }
}

static void detachJavaThread(){
    auto javaVM = GetJavaVM();
    javaVM->DetachCurrentThread();
}

AutoLuaEngineService::AutoLuaEngineService(JNIEnv *env,
                                           jobject obj,
                                           jobject display,
                                           jobject inputManager,
                                           bool isRoot)
    :state_(ALEState::kIdle),
     display_(display),
     inputManager_(&display_,inputManager,isRoot),
    running_(false){
    this->thiz = env->NewWeakGlobalRef(obj);
    jclass aClass = env->FindClass("com/autolua/engine/core/AutoLuaEngineOnLocal");
    newLuaContextMethodID = env->GetMethodID(aClass, "newLuaContext", "()J");
    releaseContextMethodID = env->GetMethodID(aClass, "releaseContext", "(J)V");
    getModuleMethodID = env->GetMethodID(aClass,"getModule",
                                         "(Ljava/lang/String;)Lcom/autolua/engine/core/AutoLuaEngine$CodeProvider$Code;");
    getFileMethodID = env->GetMethodID(aClass,"getFile","(Ljava/lang/String;)Lcom/autolua/engine/core/AutoLuaEngine$CodeProvider$Code;");
    getResourceMethodID = env->GetMethodID(aClass,"getResource", "(Ljava/lang/String;)[B");
    onStateChangedMethodID = env->GetMethodID(aClass,"onStateChanged", "(II)V");
    onScriptLogMethodID = env->GetMethodID(aClass,"onScriptLog", "(ILjava/lang/String;I[B)V");
    dumpNodeHierarchyMethodID = env->GetMethodID(aClass,"dumpNodeHierarchy", "(Z)Ljava/lang/String;");
    this->clazz = (jclass)env->NewWeakGlobalRef(aClass);
    env->DeleteLocalRef(aClass);

    aClass = env->FindClass("com/autolua/engine/core/AutoLuaEngine$CodeProvider$Code");
    codeTypeField = env->GetFieldID(aClass, "nType", "I");
    codeContentField = env->GetFieldID(aClass, "code", "[B");
    codeClazz = (jclass)env->NewWeakGlobalRef(aClass);
    env->DeleteLocalRef(aClass);

#ifdef AUTOLUA_ENABLE_REMOTE
    this->eventLoop_ = std::make_shared<hv::EventLoop>();
    this->serviceManager_ = std::make_shared<ServiceManager>(this->eventLoop_);
    this->serviceManager_->init();
#endif
    this->luaStateFactory_ = std::make_shared<LuaStateFactory>(this);
    this->observer_ = std::make_shared<LuaInterpreterObserver>(this);
    this->localCodeProvider_ = std::make_shared<InterpreterCodeProvider>(this);
    this->localResourceProvider_ = std::make_shared<InterpreterResourceProvider>(this);

    this->interpreter_ = std::make_shared<LuaInterpreter>(luaStateFactory_);
    this->interpreter_->onInitializeLuaThread(attachJavaThread);
    this->interpreter_->onReleaseLuaThreadBefore(detachJavaThread);
    this->interpreter_->attach(this->observer_);
    this->interpreter_->addCodeProvider(this->localCodeProvider_);
    this->interpreter_->addResourceProvider(this->localResourceProvider_);
#ifdef AUTOLUA_ENABLE_REMOTE
    this->serviceManager_->setLuaInterpreter(this->interpreter_);
    this->interpreter_->addCodeProvider(this->serviceManager_->getCodeProvider());
    this->interpreter_->addResourceProvider(this->serviceManager_->getResourceProvider());
    this->interpreter_->attach(this->serviceManager_->getObserver());
#endif

    std::weak_ptr<LuaInterpreter::ResourceProvider> weakRes = this->localResourceProvider_;
    std::weak_ptr<LuaInterpreter> weakInterp = this->interpreter_;
    setResourceProvider([weakRes, weakInterp](const std::string path, std::string& out) -> bool {
        auto provider = weakRes.lock();
        auto interp = weakInterp.lock();
        if (!provider || !interp) return false;
        int r = provider->loadResource(interp->signalEvent(), path.c_str(), out);
        return r == 0 && !out.empty();
    });

#ifdef AUTOLUA_ENABLE_REMOTE
    thread_ = std::thread(std::bind(&AutoLuaEngineService::onRun,this));
#endif
}

AutoLuaEngineService::~AutoLuaEngineService() {
    destroy();
}


void AutoLuaEngineService::interrupt() {
    interpreter_->interrupt();
}

void AutoLuaEngineService::pause() {
    interpreter_->pause();
}

void AutoLuaEngineService::resume() {
    interpreter_->resume();
}

void AutoLuaEngineService::emitScriptLog(int level, const std::string& source, int line, const std::string& message) {
    if (!thiz || !onScriptLogMethodID) return;
    if (message.find("__AL2_VT_") != std::string::npos) return;
    auto env = GetJNIEnv();
    if (!env) return;
    jobject localObj = env->NewLocalRef(thiz);
    if (!localObj) return;
    jstring jSource = env->NewStringUTF(source.c_str());
    jbyteArray jMsg = env->NewByteArray((jsize)message.size());
    if (jMsg && !message.empty()) {
        env->SetByteArrayRegion(jMsg, 0, (jsize)message.size(), reinterpret_cast<const jbyte*>(message.data()));
    }
    env->CallVoidMethod(localObj, onScriptLogMethodID, (jint)level, jSource, (jint)line, jMsg);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (jMsg) env->DeleteLocalRef(jMsg);
    if (jSource) env->DeleteLocalRef(jSource);
    env->DeleteLocalRef(localObj);
}

static void appendLuaArg(lua_State* L, int index, std::string& out) {
    switch (lua_type(L, index)) {
        case LUA_TBOOLEAN:
            out.append(lua_toboolean(L, index) ? "true" : "false");
            break;
        case LUA_TNUMBER:
            if (lua_isinteger(L, index)) {
                out.append(std::to_string(lua_tointeger(L, index)));
            } else {
                out.append(std::to_string(lua_tonumber(L, index)));
            }
            break;
        case LUA_TSTRING: {
            size_t size = 0;
            const char* str = lua_tolstring(L, index, &size);
            if (str) out.append(str, size);
            break;
        }
        case LUA_TNONE:
        case LUA_TNIL:
            out.append("nil");
            break;
        default:
            out.append(luaL_typename(L, index))
               .append("@")
               .append(std::to_string(reinterpret_cast<uint64_t>(lua_topointer(L, index))));
            break;
    }
}

int AutoLuaEngineService::lLogImpl(lua_State* L, AutoLuaEngineService* engine, int level) {
    std::string message;
    int top = lua_gettop(L);
    for (int i = 1; i <= top; ++i) {
        if (i > 1) message.append("  ");
        appendLuaArg(L, i, message);
    }
    lua_Debug debug;
    memset(&debug, 0, sizeof(debug));
    lua_getstack(L, 1, &debug);
    lua_getinfo(L, "Sl", &debug);
    std::string src = debug.source ? debug.source : "";
    int line = debug.currentline;
    if (engine) {
#ifdef AUTOLUA_ENABLE_REMOTE
        if (auto dbg = engine->debugService_) {
            dbg->sendLog(level, src.c_str(), line, message);
        }
#endif
        engine->emitScriptLog(level, src, line, message);
    }
    return 0;
}

int AutoLuaEngineService::lPrint(lua_State* L) {
    return lLogImpl(L, static_cast<AutoLuaEngineService*>(lua_touserdata(L, lua_upvalueindex(1))), 1);
}
int AutoLuaEngineService::lLogD(lua_State* L) {
    return lLogImpl(L, static_cast<AutoLuaEngineService*>(lua_touserdata(L, lua_upvalueindex(1))), 0);
}
int AutoLuaEngineService::lLogI(lua_State* L) {
    return lLogImpl(L, static_cast<AutoLuaEngineService*>(lua_touserdata(L, lua_upvalueindex(1))), 1);
}
int AutoLuaEngineService::lLogW(lua_State* L) {
    return lLogImpl(L, static_cast<AutoLuaEngineService*>(lua_touserdata(L, lua_upvalueindex(1))), 2);
}
int AutoLuaEngineService::lLogE(lua_State* L) {
    return lLogImpl(L, static_cast<AutoLuaEngineService*>(lua_touserdata(L, lua_upvalueindex(1))), 3);
}


void AutoLuaEngineService::stop() {
    auto expected = ALEState::kRunning;
    if(state_.compare_exchange_strong(expected,ALEState::kStopping)){
#ifdef AUTOLUA_ENABLE_REMOTE
        eventLoop_->runInLoop([this]() {
            notifyStateChanged(ALEState::kStopping);
            if(auto p = debugService_) p->stop();
            serviceManager_->stop();
            interpreter_->interrupt();
        });
#else
        notifyStateChanged(ALEState::kStopping);
        if (interpreter_) interpreter_->interrupt();
#endif
    }
}


void AutoLuaEngineService::destroy() {
    stop();
#ifdef AUTOLUA_ENABLE_REMOTE
    if (eventLoop_) eventLoop_->stop();
#endif
    setResourceProvider(nullptr);
    if(interpreter_ != nullptr){
        interpreter_->destroy();
        interpreter_ = nullptr;
    }
    auto env = GetJNIEnv();
    if(thiz){
        env->DeleteWeakGlobalRef(thiz);
        thiz = nullptr;
    }
    if(clazz){
        env->DeleteWeakGlobalRef(clazz);
        clazz = nullptr;
    }
    if(codeClazz){
        env->DeleteWeakGlobalRef(codeClazz);
        codeClazz = nullptr;
    }
#ifdef AUTOLUA_ENABLE_REMOTE
    if (thread_.joinable()) {
        thread_.join();
    }
#endif
}

int AutoLuaEngineService::execute(const char *code, int32_t len, int codeType, int flags) {
    return interpreter_->execute(
        std::string(code, len),
        LuaInterpreter::CodeMode(codeType),
        flags,
        [this](int resultCode, int /*resultIndex*/, lua_State* L) {
            if (resultCode != LUA_OK && resultCode != LUA_ERRRUN && L) {
                size_t sz = 0;
                const char* err = lua_tolstring(L, -1, &sz);
                std::string msg = err ? std::string(err, sz) : "script load error";
#ifdef AUTOLUA_ENABLE_REMOTE
                if (auto dbg = debugService_) dbg->sendLog(3, "bootstrap", 0, msg);
#endif
                emitScriptLog(3, "bootstrap", 0, msg);
            }
        },
        [this](lua_State* L) -> int {
            size_t rawSize = 0;
            const char* rawMsg = lua_tolstring(L, -1, &rawSize);
            std::string raw = rawMsg ? std::string(rawMsg, rawSize) : "unknown error";
            lua_Debug debug;
            memset(&debug, 0, sizeof(debug));
            lua_getstack(L, 1, &debug);
            lua_getinfo(L, "Sl", &debug);
            std::string src = debug.source ? debug.source : "";
            int line = debug.currentline;
            bool isInterrupt = (raw == "interrupt") ||
                               (raw.size() >= 11 && raw.compare(raw.size() - 11, 11, ": interrupt") == 0);
            if (isInterrupt) {
                std::string infoMsg = "脚本已停止";
#ifdef AUTOLUA_ENABLE_REMOTE
                if (auto dbg = debugService_) dbg->sendLog(1, src.c_str(), line, infoMsg);
#endif
                emitScriptLog(1, src, line, infoMsg);
                return 1;
            }
            luaL_traceback(L, L, raw.c_str(), 1);
            size_t tbSize = 0;
            const char* tb = lua_tolstring(L, -1, &tbSize);
            std::string msg = tb ? std::string(tb, tbSize) : raw;
#ifdef AUTOLUA_ENABLE_REMOTE
            if (auto dbg = debugService_) dbg->sendLog(3, src.c_str(), line, msg);
#endif
            emitScriptLog(3, src, line, msg);
            return 1;
        }
    );
}

#ifdef AUTOLUA_ENABLE_REMOTE
bool AutoLuaEngineService::addService(const RemoteServerInfo info) {
    return serviceManager_->addService(info);
}

void AutoLuaEngineService::removeService(const std::string &name) {
    serviceManager_->removeService(name);
}

void AutoLuaEngineService::startDebugService(const RemoteServerInfo info) {
    LOGD("starting debug service");
    debugService_.reset();
    std::shared_ptr parser = std::make_shared<JsonRPCParser>();
    debugService_ = std::make_shared<DebugService>(info,parser,eventLoop_);
    LOGD("debug service created");
    if(debugService_->init()){
        LOGD("debug service init success");
        debugService_->setLuaInterpreter(interpreter_);
        debugService_->setLogCallback([this](int lv, const std::string& src, int ln, const std::string& msg) {
            emitScriptLog(lv, src, ln, msg);
        });
        debugService_->setStateListener([this](ALEState state){
            if(auto father = fatherService_) father->debuggerStateChanged(state);
            auto env = GetJNIEnv();
            env->CallVoidMethod(thiz,onStateChangedMethodID,(jint)state,(jint)Target::kDebugger);
        });
        debugService_->onScreenShotRequest([this](uint32_t format, uint32_t quality, uint32_t maxWidth,
                                                  std::vector<uint8_t>& data, uint32_t& outW, uint32_t& outH){
            auto fmt = (format == 1) ? Display::SCREEN_SHOT_FORMAT::kJpeg : Display::SCREEN_SHOT_FORMAT::kPng;
            int w = 0, h = 0;
            display_.screenshot(-1,-1,-1,-1,fmt,data,(int)quality,(int)maxWidth,&w,&h);
            if (w > 0) outW = (uint32_t)w;
            if (h > 0) outH = (uint32_t)h;
        });
        debugService_->onDumpNodeRequest([this](bool visibleOnly, std::string& outError) -> std::string {
            auto env = GetJNIEnv();
            if (!env || !thiz || !dumpNodeHierarchyMethodID) {
                outError = "JNI environment unavailable";
                return "";
            }
            jobject localObj = env->NewLocalRef(thiz);
            if (!localObj) {
                outError = "Engine instance released";
                return "";
            }
            jstring jRes = (jstring)env->CallObjectMethod(localObj, dumpNodeHierarchyMethodID, (jboolean)visibleOnly);
            env->DeleteLocalRef(localObj);
            if (env->ExceptionCheck()) {
                jthrowable ex = env->ExceptionOccurred();
                env->ExceptionClear();
                if (ex) {
                    jclass thrCls = env->FindClass("java/lang/Throwable");
                    jmethodID getMsg = thrCls ? env->GetMethodID(thrCls, "getMessage", "()Ljava/lang/String;") : nullptr;
                    jstring msgStr = getMsg ? (jstring)env->CallObjectMethod(ex, getMsg) : nullptr;
                    if (msgStr) {
                        const char* c = env->GetStringUTFChars(msgStr, nullptr);
                        if (c) {
                            outError = c;
                            env->ReleaseStringUTFChars(msgStr, c);
                        }
                        env->DeleteLocalRef(msgStr);
                    }
                    if (thrCls) env->DeleteLocalRef(thrCls);
                    env->DeleteLocalRef(ex);
                }
                if (outError.empty()) outError = "dumpNodeHierarchy failed";
                if (jRes) env->DeleteLocalRef(jRes);
                return "";
            }
            if (!jRes) return "";
            const char* chars = env->GetStringUTFChars(jRes, nullptr);
            std::string result = chars ? std::string(chars) : "";
            if (chars) env->ReleaseStringUTFChars(jRes, chars);
            env->DeleteLocalRef(jRes);
            return result;
        });
        debugService_->start();
    }else {
        LOGD("startDebugService failed");
    }
}

void AutoLuaEngineService::stopDebugService() {
    if(auto p = debugService_) p->stop();
}

void AutoLuaEngineService::startFatherService(const RemoteServerInfo& info) {
    if(!fatherService_) {
        fatherService_ = std::make_shared<FatherService>(info,std::make_shared<JsonRPCParser>(),eventLoop_);
        fatherService_->setLuaInterpreter(interpreter_);
        fatherService_->onStartDebugServiceCommand([this](const RemoteServerInfo& info){
            startDebugService(info);
        });
        fatherService_->onStopDebugServiceCommand([this](){
            stopDebugService();
        });
        fatherService_->onStopEngineCommand([this](){
            stop();
        });
        fatherService_->onSetRootDir([this](const std::string& dir){
            setRootDir(dir.c_str());
        });
    }
}
#endif

void AutoLuaEngineService::notifyStateChanged(ALEState state) {
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto father = fatherService_) father->engineStateChanged(state);
#endif
    auto env = GetJNIEnv();
    if (!env || !thiz) return;
    env->CallVoidMethod(thiz,onStateChangedMethodID,(jint)state,(jint)Target::kEngine);
}

int AutoLuaEngineService::start() {
    auto expected = ALEState::kIdle;
    if(state_.compare_exchange_strong(expected,ALEState::kStarting)){
#ifdef AUTOLUA_ENABLE_REMOTE
        eventLoop_->resume();
        eventLoop_->runInLoop([this](){
            notifyStateChanged(ALEState::kStarting);
            if(auto q = debugService_) q->start();
            serviceManager_->start();
            state_.store(ALEState::kRunning);
            notifyStateChanged(ALEState::kRunning);
        });
#else
        notifyStateChanged(ALEState::kStarting);
        state_.store(ALEState::kRunning);
        notifyStateChanged(ALEState::kRunning);
#endif
        return 0;
    }
    return 1;
}

void AutoLuaEngineService::onRun() {
#ifdef AUTOLUA_ENABLE_REMOTE
    attachJavaThread();
    eventLoop_->run();
    detachJavaThread();
#endif
};



void AutoLuaEngineService::setRootDir(const char *dir) {
    std::unique_lock lock(rootDirMutex);
    rootDir.assign(dir);
}

std::string AutoLuaEngineService::getRootDir() {
    std::shared_lock lock(rootDirMutex);
    return rootDir;
}

int AutoLuaEngineService::getState(AutoLuaEngineService::Target target) {
    switch (target) {
        case Target::kEngine:
            return static_cast<int>(state_.load());
        case Target::kWorker:
            return static_cast<int>(interpreter_->getState());
        case Target::kDebugger:
#ifdef AUTOLUA_ENABLE_REMOTE
            if(auto p = debugService_) return static_cast<int>(p->getState());
#endif
            break;
    }
    return static_cast<int>(ALEState::kIdle);
}

void AutoLuaEngineService::waitForStop() {
#ifdef AUTOLUA_ENABLE_REMOTE
    if (thread_.joinable()) {
        thread_.join();
    }
#endif
}


extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_stopNative(JNIEnv *env, jobject thiz,
                                                             jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    service->stop();
}

static int lTickCount(lua_State* L) {
    auto now = std::chrono::steady_clock::now().time_since_epoch();
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now).count();
    lua_pushinteger(L, static_cast<lua_Integer>(ms));
    return 1;
}

lua_State *AutoLuaEngineService::LuaStateFactory::create() {
    auto jniEnv = GetJNIEnv();
    auto ptr = jniEnv->CallLongMethod(engine->thiz, engine->newLuaContextMethodID);
    auto L = (lua_State*)ptr;
    auto aRootDir = engine->getRootDir();
    if(!aRootDir.empty()) {
        lua_pushlstring(L,aRootDir.c_str(),aRootDir.size());
        lua_setglobal(L,"ROOT_DIR");
    }
    injectOther(L);
    engine->display_.injectToLua(L);
    engine->inputManager_.injectToLua(L);
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->debugService_)p->setup(L);
    if(auto p = engine->fatherService_)p->setup(L);
    engine->serviceManager_->setup(L);
#endif
    lua_pushlightuserdata(L, engine);
    lua_pushcclosure(L, AutoLuaEngineService::lPrint, 1);
    lua_setglobal(L, "print");
    lua_createtable(L, 0, 4);
    luaL_Reg logMethods[] = {
        {"d", AutoLuaEngineService::lLogD},
        {"i", AutoLuaEngineService::lLogI},
        {"w", AutoLuaEngineService::lLogW},
        {"e", AutoLuaEngineService::lLogE},
        {nullptr, nullptr}
    };
    lua_pushlightuserdata(L, engine);
    luaL_setfuncs(L, logMethods, 1);
    lua_setglobal(L, "Log");
    injectJsonToLua(L);
    lua_pushcfunction(L, lTickCount);
    lua_setglobal(L, "tickCount");
    return (lua_State*)ptr;
}

void AutoLuaEngineService::LuaStateFactory::release(lua_State *L) {
    auto context = toLuaContext(L);
    auto jniEnv = context->env;
    jniEnv->CallVoidMethod(engine->thiz, engine->releaseContextMethodID, (jlong)L);
}

#ifdef AUTOLUA_ENABLE_REMOTE
#define JAVA2CPP_STR(env,jclazz,jobj,cobj,name) {    auto value = env->GetObjectField(jobj, env->GetFieldID(jclazz, #name, "Ljava/lang/String;")); \
if(value){auto sValue = env->GetStringUTFChars((jstring)value, nullptr);if(sValue) {cobj.name = sValue; env->ReleaseStringUTFChars((jstring)value, sValue);}env->DeleteLocalRef(value); }\
}

static bool javaRPCServiceInfo2CppRPCServiceInfo(JNIEnv*env,jobject jobj,ServiceInfo &info){
    auto clazz = env->GetObjectClass(jobj);
    JAVA2CPP_STR(env,clazz,jobj,info,name);
    auto methods = env->GetObjectField(jobj, env->GetFieldID(clazz, "methods", "Ljava/util/List;"));
    if(methods){
        auto methodsClazz = env->GetObjectClass(methods);
        jmethodID sizeMethod = env->GetMethodID(methodsClazz, "size", "()I");
        jmethodID getMethod = env->GetMethodID(methodsClazz, "get", "(I)Ljava/lang/Object;");
        auto size = env->CallIntMethod(methods, sizeMethod);
        for(int i = 0; i < size; i++){
            auto method = env->CallObjectMethod(methods, getMethod, i);
            auto str = env->GetStringUTFChars((jstring)method, nullptr);
            if(str){
                info.methodsName.insert(str);
                env->ReleaseStringUTFChars((jstring)method, str);
            }
            env->DeleteLocalRef(method);
        }
        env->DeleteLocalRef(methodsClazz);
        env->DeleteLocalRef(methods);
    }
    env->DeleteLocalRef(clazz);
    return true;
}

static void javaRemoteServiceInfo2CRemoteServiceInfo(JNIEnv *env, jobject remote_service_info, RemoteServerInfo &info) {
    auto clazz = env->GetObjectClass(remote_service_info);
    JAVA2CPP_STR(env, clazz, remote_service_info, info,name);
    JAVA2CPP_STR(env, clazz, remote_service_info, info,host);
    JAVA2CPP_STR(env,clazz,remote_service_info,info,auth);
    jfieldID port = env->GetFieldID(clazz, "port", "I");
    info.port = env->GetIntField(remote_service_info, port);
    jfieldID services = env->GetFieldID(clazz, "services", "I");
    info.services = env->GetIntField(remote_service_info, services);
    LOGE("services %d\n",info.services);
    jfieldID rpcServices = env->GetFieldID(clazz, "rpcServices", "Ljava/util/List;");
    auto rpcServicesList = (jobject)env->GetObjectField(remote_service_info, rpcServices);
    if(rpcServicesList){
        auto rpcServicesListClazz = env->GetObjectClass(rpcServicesList);
        jmethodID sizeMethod = env->GetMethodID(rpcServicesListClazz, "size", "()I");
        jmethodID getMethod = env->GetMethodID(rpcServicesListClazz, "get", "(I)Ljava/lang/Object;");
        auto size = env->CallIntMethod(rpcServicesList, sizeMethod);
        for(int i = 0; i < size; i++){
            auto rpcService = env->CallObjectMethod(rpcServicesList, getMethod, i);
            ServiceInfo serviceInfo;
            if(javaRPCServiceInfo2CppRPCServiceInfo(env,rpcService,serviceInfo)){
                info.rpcServices.insert(serviceInfo);
            }
            env->DeleteLocalRef(rpcService);
        }
        env->DeleteLocalRef(rpcServicesListClazz);
        env->DeleteLocalRef(rpcServicesList);
    }
    env->DeleteLocalRef(clazz);
}
#endif

extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_addRemoteServiceNative(JNIEnv *env,
                                                                         jobject thiz,
                                                                         jlong ptr,
                                                                         jobject remote_server_configure) {
#ifdef AUTOLUA_ENABLE_REMOTE
    RemoteServerInfo info;
    javaRemoteServiceInfo2CRemoteServiceInfo(env,remote_server_configure,info);
    auto service = (AutoLuaEngineService*)ptr;
    service->addService(info);
#endif
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_removeRemoteServiceNative(JNIEnv *env,
                                                                            jobject thiz,
                                                                            jlong ptr,
                                                                            jstring name) {
#ifdef AUTOLUA_ENABLE_REMOTE
    auto service = (AutoLuaEngineService*)ptr;
    auto str = env->GetStringUTFChars(name, nullptr);
    if(str){
        service->removeService(str);
        env->ReleaseStringUTFChars(name, str);
    }
#endif
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_startDebugService(JNIEnv *env,
                                                                    jobject thiz, jlong ptr,
                                                                    jobject configure) {
#ifdef AUTOLUA_ENABLE_REMOTE
    RemoteServerInfo info;
    javaRemoteServiceInfo2CRemoteServiceInfo(env,configure,info);
    auto service = (AutoLuaEngineService*)ptr;
    service->startDebugService(info);
#endif
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_stopDebugService(JNIEnv *env, jobject thiz,
                                                                   jlong ptr) {
#ifdef AUTOLUA_ENABLE_REMOTE
    auto service = (AutoLuaEngineService*)ptr;
    service->stopDebugService();
#endif
}

void AutoLuaEngineService::LuaInterpreterObserver::onStateChange(ALEState state) {
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->debugService_) p->onStateChange(state);
    if(auto p = engine->fatherService_) p->onStateChange(state);
#endif
    auto env = GetJNIEnv();
    if (!env || !engine->thiz) return;
    env->CallVoidMethod(engine->thiz,engine->onStateChangedMethodID,(jint)state,(jint)Target::kWorker);
}

static int readSource(const std::string&path,std::string &out){
    FILE *f = fopen(path.c_str(),"rb");
    if(f){
        fseek(f,0,SEEK_END);
        auto size = ftell(f);
        fseek(f,0,SEEK_SET);
        out.resize(size);
        fread((void*)out.data(),1,size,f);
        fclose(f);
        return 0;
    }
    return -1;
}

static int decryptScriptBuffer(std::string &out, const char* label, bool *wasEncrypted = nullptr) {
    bool wasEnc = false;
    bool isBc = false;
    if (!autolua::crypto::decryptIfNeeded(out, &wasEnc, &isBc)) {
        LOGE("Failed to decrypt script: %s", label ? label : "");
        out.clear();
        return -1;
    }
    if (wasEncrypted) *wasEncrypted = wasEnc;
    return 0;
}

static int loadLocalScript(const std::string &root,const std::string &path, std::string &out){
    auto pathOne = root + path;
    if(readSource(pathOne,out) == 0) {
        return decryptScriptBuffer(out, pathOne.c_str());
    }
    auto pathTwo = root + "libs/" + path;
    if(readSource(pathTwo,out) == 0) {
        return decryptScriptBuffer(out, pathTwo.c_str());
    }
    return -1;
}


int
AutoLuaEngineService::InterpreterCodeProvider::loadModule(LuaInterpreter::SignalEvent *signalEvent,
                                                          const char *path, std::string &out,
                                                          int &type) {
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->debugService_){
        int r = p->loadModule(signalEvent,path,out,type);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif
    {
        auto scriptRootDir = engine->getRootDir();
        if(!scriptRootDir.empty()){
            scriptRootDir.append("src/");
            std::string targetPath(path);
            for(auto &c:targetPath){
                if(c == '.') c = '/';
            }
            const std::string candidates[] = {
                targetPath + ".lua",
                targetPath,
                targetPath + "/init.lua"
            };
            for (const auto& cand : candidates) {
                if(loadLocalScript(scriptRootDir,cand,out) == 0){
                    type = (int)LuaInterpreter::CodeMode::kTextOrBinary;
                    return 0;
                }
            }
        }
    }

#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->fatherService_){
        int r = p->loadModule(signalEvent,path,out,type);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif

    auto env = GetJNIEnv();
    auto jpath = env->NewStringUTF(path);
    auto code = env->CallObjectMethod(engine->thiz, engine->getModuleMethodID, jpath);
    env->DeleteLocalRef(jpath);
    if(env->ExceptionCheck()){
        env->ExceptionClear();
        if(code) env->DeleteLocalRef(code);
        return -1;
    }
    if(code){
        auto nType = env->GetIntField(code, engine->codeTypeField);
        auto content = (jbyteArray)env->GetObjectField(code, engine->codeContentField);
        env->DeleteLocalRef(code);
        if(content){
            auto len = env->GetArrayLength(content);
            auto data = env->GetByteArrayElements(content, nullptr);
            if(data){
                out.assign((const char*)data, len);
                env->ReleaseByteArrayElements(content, (jbyte*)data, JNI_ABORT);
            }
            env->DeleteLocalRef(content);
            bool wasEnc = false;
            if(decryptScriptBuffer(out, path, &wasEnc) != 0){
                return -1;
            }
            type = wasEnc ? (int)LuaInterpreter::CodeMode::kTextOrBinary : nType;
        }
    }
    return 0;
}

int
AutoLuaEngineService::InterpreterCodeProvider::loadFile(LuaInterpreter::SignalEvent *signalEvent,
                                                        const char *path, std::string &out,
                                                        int &type) {
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->debugService_){
        int r = p->loadFile(signalEvent,path,out,type);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif

    {
        auto scriptRootDir = engine->getRootDir();
        if(!scriptRootDir.empty()){
            std::string targetPath(path);
            std::string srcDir = scriptRootDir + "src/";
            LOGI("loadFile %s  root %s",targetPath.c_str(),srcDir.c_str());
            if(loadLocalScript(srcDir,targetPath,out) == 0) {
                type = (int)LuaInterpreter::CodeMode::kTextOrBinary;
                return 0;
            }
            if(targetPath.find("..") == std::string::npos && readSource(scriptRootDir + targetPath, out) == 0) {
                if (decryptScriptBuffer(out, targetPath.c_str()) != 0) {
                    return -1;
                }
                type = (int)LuaInterpreter::CodeMode::kTextOrBinary;
                return 0;
            }
        }
    }


#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->fatherService_){
        int r = p->loadFile(signalEvent,path,out,type);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif


    auto env = GetJNIEnv();
    auto jpath = env->NewStringUTF(path);
    auto code = env->CallObjectMethod(engine->thiz, engine->getFileMethodID, jpath);
    env->DeleteLocalRef(jpath);
    if(env->ExceptionCheck()){
        env->ExceptionClear();
        if(code) env->DeleteLocalRef(code);
        return -1;
    }
    if(code){
        auto nType = env->GetIntField(code, engine->codeTypeField);
        auto content = (jbyteArray)env->GetObjectField(code, engine->codeContentField);
        env->DeleteLocalRef(code);
        if(content){
            auto len = env->GetArrayLength(content);
            auto data = env->GetByteArrayElements(content, nullptr);
            if(data){
                out.assign((const char*)data, len);
                env->ReleaseByteArrayElements(content, (jbyte*)data, JNI_ABORT);
            }
            env->DeleteLocalRef(content);
            bool wasEnc = false;
            if(decryptScriptBuffer(out, path, &wasEnc) != 0){
                return -1;
            }
            type = wasEnc ? (int)LuaInterpreter::CodeMode::kTextOrBinary : nType;
        }
    }
    return 0;
}



int AutoLuaEngineService::InterpreterResourceProvider::loadResource(
        LuaInterpreter::SignalEvent *signalEvent, const char *path, std::string &out) {
#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->debugService_){
        int r = p->loadResource(signalEvent,path,out);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif
    {
        auto scriptRootDir = engine->getRootDir();
        if(!scriptRootDir.empty()){
            scriptRootDir.append("res/");
            scriptRootDir.append(path);
            if(readSource(scriptRootDir,out) == 0) return 0;
        }
    }

#ifdef AUTOLUA_ENABLE_REMOTE
    if(auto p = engine->fatherService_){
        int r = p->loadResource(signalEvent,path,out);
        if(r != 0) return r;
        if(!out.empty()) return 0;
    }
#endif

    auto env = GetJNIEnv();
    auto jpath = env->NewStringUTF(path);
    auto buffer = (jbyteArray )env->CallObjectMethod(engine->thiz, engine->getResourceMethodID, jpath);
    env->DeleteLocalRef(jpath);
    if (buffer != nullptr) {
        auto address = env->GetByteArrayElements(buffer, nullptr);
        auto capacity = env->GetArrayLength(buffer);
        out.assign((char *)address, capacity);
        env->ReleaseByteArrayElements(buffer, (jbyte *)address, JNI_ABORT);
        env->DeleteLocalRef(buffer);
    }
    return 0;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_startFatherService(JNIEnv *env,
                                                                     jobject thiz, jlong ptr,
                                                                     jobject configure) {
#ifdef AUTOLUA_ENABLE_REMOTE
    RemoteServerInfo info;
    javaRemoteServiceInfo2CRemoteServiceInfo(env,configure,info);
    auto service = (AutoLuaEngineService*)ptr;
    service->startFatherService(info);
#endif
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_00024Companion_changeLogChannel(
        JNIEnv *env, jobject thiz, jint channel) {
    changeLogChannel(channel);
}
extern "C"
JNIEXPORT jint JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_start(JNIEnv *env, jobject thiz,
                                                        jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    return service->start();
}
extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_setRootDir(JNIEnv *env, jobject thiz,
                                                             jlong ptr, jstring root_dir) {
    auto service = (AutoLuaEngineService*)ptr;
    auto str = env->GetStringUTFChars(root_dir, nullptr);
    if(str){
        service->setRootDir(str);
        env->ReleaseStringUTFChars(root_dir, str);
    }
}
extern "C"
JNIEXPORT jint JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_getState(JNIEnv *env, jobject thiz, jlong ptr,
                                                           jint target) {
    auto service = (AutoLuaEngineService*)ptr;
    return service->getState((AutoLuaEngineService::Target)target);
}

extern "C"
JNIEXPORT jint JNI_OnLoad(JavaVM * vm, void * reserved)
{
    JNIEnv * env = NULL;
    if (vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK)
        return -1;
    InitJavaVM(vm);
    LOGE("JNI_OnLoad success\n");
    return  JNI_VERSION_1_6;
}

extern "C"
JNIEXPORT void JNI_OnUnload(JavaVM * vm, void * reserved)
{
    JNIEnv * env = NULL;
    if (vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK)
        return;
    LOGE("JNI_OnUnload success\n");
}

extern "C"
JNIEXPORT void JNICALL
Java_com_autolua_engine_core_AutoLuaEngineOnLocal_waitForStop(JNIEnv *env, jobject thiz,
                                                              jlong ptr) {
    auto service = (AutoLuaEngineService*)ptr;
    service->waitForStop();
}