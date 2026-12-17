//
// Created by lizhi on 2022/4/22.
//

#include "Display.h"

#include <lua.hpp>
#include <memory.h>
#include <mutex>
#include <csetjmp>
#include "util.h"
#include "lua_vision.h"
#include <lodepng.h>
#include "lua_context.h"
#include "mlua.h"
#include "my_log.h"
#define DISPLAY_CLASS_NAME "com/autolua/engine/extension/display/Display"
#define DISPLAY_CODEC_CLASS_NAME "com/autolua/engine/extension/display/DisplayCodec"
#define BYTEBUFFER_CLASS_NAME "java/nio/ByteBuffer"
#define CLASS_ARG(className) "L" className ";"
#define ARGS(args) "(" args ")"

static jmp_buf panic_jump;


Display::Display(jobject obj)
    : Bitmap(), keepDisplay_(false), autoResetOnRotate_(true), displayCodecClassID_(nullptr), encodeMethodID_(nullptr){
    JNIEnv*env = GetJNIEnv();
    obj_ = obj ? env->NewGlobalRef(obj) : nullptr;

#define SET_JAVA_METHOD(methodName,classID,result,...) methodName##MethodID = env->GetMethodID(classID,#methodName,ARGS(__VA_ARGS__)result)
    jobject local = env->FindClass(DISPLAY_CLASS_NAME);
    displayClassID_ = local ? (jclass)env->NewGlobalRef(local) : nullptr;
    env->DeleteLocalRef(local);
    jclass codecLocal = env->FindClass(DISPLAY_CODEC_CLASS_NAME);
    if (codecLocal) {
        displayCodecClassID_ = (jclass)env->NewGlobalRef(codecLocal);
        encodeMethodID_ = env->GetStaticMethodID(
            displayCodecClassID_,
            "encode",
            "(Ljava/nio/ByteBuffer;IIIIII[I)[B"
        );
        env->DeleteLocalRef(codecLocal);
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    SET_JAVA_METHOD(getRotation, displayClassID_, "I");
    SET_JAVA_METHOD(initialize, displayClassID_, "Z", "II");
    SET_JAVA_METHOD(getDisplayBuffer, displayClassID_, CLASS_ARG(BYTEBUFFER_CLASS_NAME));
    SET_JAVA_METHOD(getHeight, displayClassID_, "I");
    SET_JAVA_METHOD(getWidth, displayClassID_, "I");
    SET_JAVA_METHOD(getRowStride, displayClassID_, "I");
    SET_JAVA_METHOD(getPixelStride, displayClassID_, "I");
    SET_JAVA_METHOD(isChangeDirection, displayClassID_, "Z");
    SET_JAVA_METHOD(update, displayClassID_, "V");
#undef SET_JAVA_METHOD


    jmethodID method = env->GetMethodID(displayClassID_,"getBaseWidth", "()I");
    baseWidth_ = env->CallIntMethod(obj_,method);
    method = env->GetMethodID(displayClassID_,"getBaseHeight","()I");
    baseHeight_ = env->CallIntMethod(obj_,method);
    method = env->GetMethodID(displayClassID_,"getBaseDensity","()I");
    baseDensity_ = env->CallIntMethod(obj_,method);
    method = env->GetMethodID(displayClassID_,"getBaseDirection","()I");
    baseDirection_ = env->CallIntMethod(obj_,method);
    update();
}

bool Display::isChangeDirection() {
    JNIEnv*env = GetJNIEnv();
    return env->CallBooleanMethod(obj_,isChangeDirectionMethodID);
}

bool Display::localReset(int w, int h) {
    JNIEnv*env = GetJNIEnv();
    int result = env->CallBooleanMethod(obj_, initializeMethodID, w, h);
    update();
    return  result;
}




int Display::copyPackedRegion(int x, int y, int x1, int y1, std::vector<unsigned char> &packed,
                              int &cropW, int &cropH, int &pixelStride) {
    std::shared_lock<std::shared_mutex> lock(mutex_);
    if (!origin_ || width_ <= 0 || height_ <= 0 || pixelStride_ <= 0) {
        return 1;
    }
    if (x == -1 && y == -1) {
        x = 0;
        y = 0;
        x1 = width_;
        y1 = height_;
    }
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x1 > width_) x1 = width_;
    if (y1 > height_) y1 = height_;
    if (x >= x1 || y >= y1) {
        return 1;
    }
    cropW = x1 - x;
    cropH = y1 - y;
    pixelStride = pixelStride_;
    int rowSize = cropW * pixelStride_;
    packed.resize((size_t)rowSize * (size_t)cropH);
    unsigned char* dst = packed.data();
    const unsigned char* src = origin_ + (size_t)x * pixelStride_ + (size_t)y * rowShift_;
    for (int i = y; i < y1; ++i) {
        memcpy(dst, src, rowSize);
        dst += rowSize;
        src += rowShift_;
    }
    return 0;
}

int Display::encodeViaAndroidBitmap(const std::vector<unsigned char> &packed, int cropW, int cropH,
                                    int pixelStride, SCREEN_SHOT_FORMAT format, int quality, int maxWidth,
                                    std::vector<unsigned char> &out, int *outW, int *outH) {
    if (!displayCodecClassID_ || !encodeMethodID_ || packed.empty()) {
        return 3;
    }
    JNIEnv* env = GetJNIEnv();
    if (!env) {
        return 3;
    }
    jobject directBuf = env->NewDirectByteBuffer(const_cast<unsigned char*>(packed.data()), (jlong)packed.size());
    if (!directBuf) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 2;
    }
    jintArray outSizeArr = env->NewIntArray(2);
    jbyteArray encoded = (jbyteArray)env->CallStaticObjectMethod(
        displayCodecClassID_,
        encodeMethodID_,
        directBuf,
        (jint)cropW,
        (jint)cropH,
        (jint)pixelStride,
        (jint)format,
        (jint)quality,
        (jint)maxWidth,
        outSizeArr
    );
    env->DeleteLocalRef(directBuf);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        if (outSizeArr) env->DeleteLocalRef(outSizeArr);
        if (encoded) env->DeleteLocalRef(encoded);
        return 2;
    }
    if (outSizeArr) {
        jint dims[2] = {cropW, cropH};
        env->GetIntArrayRegion(outSizeArr, 0, 2, dims);
        if (outW) *outW = dims[0];
        if (outH) *outH = dims[1];
        env->DeleteLocalRef(outSizeArr);
    }
    if (!encoded) {
        return 2;
    }
    jsize len = env->GetArrayLength(encoded);
    if (len <= 0) {
        env->DeleteLocalRef(encoded);
        return 2;
    }
    out.resize((size_t)len);
    env->GetByteArrayRegion(encoded, 0, len, reinterpret_cast<jbyte*>(out.data()));
    env->DeleteLocalRef(encoded);
    return 0;
}

int Display::screenshotToPng(int x, int y, int x1, int y1, std::vector<unsigned char> &out) {
    std::vector<unsigned char> data;
    int cropW = 0, cropH = 0, stride = 0;
    int copyRes = copyPackedRegion(x, y, x1, y1, data, cropW, cropH, stride);
    if (copyRes != 0) {
        return copyRes;
    }
    lodepng::State state;
    state.info_raw.colortype = stride == 4 ? LodePNGColorType::LCT_RGBA : LodePNGColorType::LCT_RGB;
    auto r = lodepng::encode(out, data, (unsigned)cropW, (unsigned)cropH, state);
    if (r) return 2;
    return 0;
}


int Display::screenshot(int x,int y,int x1,int y1,SCREEN_SHOT_FORMAT format,std::vector<unsigned  char> &out,
                        int quality, int maxWidth, int *outW, int *outH) {
    if(isChangeDirection())
        localReset(0,0);
    else
        update();
    return _screenshot(x,y,x1,y1,format,out,quality,maxWidth,outW,outH);
}


Display::~Display() {
    JNIEnv*env = GetJNIEnv();
    if (env) {
        if (displayCodecClassID_) {
            env->DeleteGlobalRef(displayCodecClassID_);
            displayCodecClassID_ = nullptr;
        }
        if (displayClassID_) {
            env->DeleteGlobalRef(displayClassID_);
            displayClassID_ = nullptr;
        }
        if (obj_) {
            env->DeleteGlobalRef(obj_);
            obj_ = nullptr;
        }
    }
}


void Display::update() {
    std::unique_lock<std::shared_mutex> lock(mutex_);
#define LocalCallIntMethod(env,method) env->CallIntMethod(obj_,method)
    JNIEnv*env = GetJNIEnv();
    if (!env || !obj_ || !updateMethodID) {
        return;
    }
    env->CallVoidMethod(obj_,updateMethodID);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    width_ = LocalCallIntMethod(env, getWidthMethodID);
    height_ = LocalCallIntMethod(env, getHeightMethodID);
    pixelStride_ = LocalCallIntMethod(env, getPixelStrideMethodID);
    rowShift_ = LocalCallIntMethod(env, getRowStrideMethodID);
    jobject buffer = env->CallObjectMethod(obj_,getDisplayBufferMethodID);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        if (buffer) env->DeleteLocalRef(buffer);
        origin_ = nullptr;
        return;
    }
    if (buffer) {
        origin_ = (unsigned char*)env->GetDirectBufferAddress(buffer);
        env->DeleteLocalRef(buffer);
    } else {
        origin_ = nullptr;
    }
}

int Display::getBaseSize(lua_State*L)
{
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    lua_pushinteger(L,display->baseWidth_);
    lua_pushinteger(L,display->baseHeight_);
    return 2;
}


int Display::getBaseDensity(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    lua_pushinteger(L,display->baseDensity_);
    return 1;
}

int Display::getBaseDirection(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    lua_pushinteger(L,display->baseDirection_);
    return 1;
}

int Display::getRotation(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    auto r = display->getRotation();
    lua_pushinteger(L,r);
    return 1;
}

int Display::isChangeDirection(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    lua_pushboolean(L, display->isChangeDirection());
    return 1;
}

int Display::autoResetScreen(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    if (lua_isboolean(L, 1)) {
        display->autoResetOnRotate_ = lua_toboolean(L, 1) != 0;
        return 0;
    }
    lua_pushboolean(L, display->autoResetOnRotate_);
    return 1;
}

int Display::reset(lua_State*L)
{
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    jint width = luaL_checkinteger(L,1);
    jint height = luaL_checkinteger(L,2);
    bool result= display->localReset(width,height);
    lua_pushboolean(L,result);
    return 1;
};

int Display::update(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    display->update();
    return 0;
}

int Display::keepDisplay(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    if(lua_isboolean(L,1)){
        display->keepDisplay_ = lua_toboolean(L,1);
        return 0;
    }
    lua_pushboolean(L,display->keepDisplay_);
    return 1;
}

int Display::updateAndKeepDisplay(lua_State *L) {
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    display->keepDisplay_= true;
    display->update();
    return 0;
}

int Display::save(lua_State*L){
    auto * display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    int x = luaL_checkinteger(L,1);
    int y = luaL_checkinteger(L,2);
    int x1 = luaL_checkinteger(L,3);
    int y1 = luaL_checkinteger(L,4);
    const char* path = luaL_checkstring(L,5);
    Display::SCREEN_SHOT_FORMAT format = Display::kPng;
    if(lua_isstring(L,6)){
        const char* formatStr = lua_tostring(L,6);
        if(strcmp(formatStr,"png") == 0)
            format = Display::kPng;
        else if(strcmp(formatStr,"jpeg") == 0 || strcmp(formatStr,"jpg") == 0)
            format = Display::kJpeg;
        else
            luaL_error(L,"unknown format %s",formatStr);
    }
    int quality = lua_isinteger(L, 7) ? (int)lua_tointeger(L, 7) : 85;
    std::vector<unsigned char> data;
    int result = display->_screenshot(x,y,x1,y1,format,data,quality,0);
    if(result != 0){
        lua_pushboolean(L,false);
        if(result == 3){
            lua_pushstring(L,"jpeg format not supported");
            return 2;
        }
        return 1;
    }
    FILE* file = fopen(path,"wb");
    if(file == nullptr){
        lua_pushboolean(L,false);
        return 1;
    }
    fwrite(data.data(),1,data.size(),file);
    fclose(file);
    lua_pushboolean(L,true);
    return 1;
}


struct Text{
    ~Text(){
        LOGE("delete text %p",this);
    }
};

int Display::transitMethod(lua_State *L) {
    auto *display = (Display*) lua_touserdata(L, lua_upvalueindex(1));
    if(display->isChangeDirection()){
        if (display->autoResetOnRotate_) {
            display->localReset(0, 0);
        } else {
            luaL_error(L,"display rotate");
        }
    }
    if (!display->isKeepDisplay()) {
        display->update();
    }
    auto method = (lua_CFunction) lua_touserdata(L,lua_upvalueindex(2));
    int nargs = lua_gettop(L);
    lua_pushlightuserdata(L, display);
    lua_pushcclosure(L, method, 1);
    lua_insert(L, 1);
    int status;
    {
        std::shared_lock<std::shared_mutex> lock(display->mutex_);
        status = lua_pcall(L, nargs, LUA_MULTRET, 0);
    }
    if (status != LUA_OK) {
        return lua_error(L);
    }
    return lua_gettop(L);
}

struct WrapCompareColorMethodContext{
    int tableIndex;
    lua_State *L;
    Display *display;
};

void Display::compareColorWrapper(const char* name, lua_CFunction method, void *data){
    auto context = (WrapCompareColorMethodContext*) data;
    lua_pushlightuserdata(context->L, context->display);
    lua_pushlightuserdata(context->L, (void*)method);
    lua_pushcclosure(context->L, transitMethod, 2);
    lua_setfield(context->L, context->tableIndex, name);
}



int Display::_screenshot(int x, int y, int x1, int y1, Display::SCREEN_SHOT_FORMAT format,
                         std::vector<unsigned char> &out, int quality, int maxWidth,
                         int *outW, int *outH) {
    std::vector<unsigned char> packed;
    int cropW = 0, cropH = 0, stride = 0;
    int copyRes = copyPackedRegion(x, y, x1, y1, packed, cropW, cropH, stride);
    if (copyRes != 0) {
        return copyRes;
    }
    if (outW) *outW = cropW;
    if (outH) *outH = cropH;
    // Prefer Android Bitmap (Skia) for JPEG, downscaled PNG, and fast PNG encoding;
    // fall back to lodepng for full-res PNG if JNI codec is unavailable.
    int encRes = encodeViaAndroidBitmap(packed, cropW, cropH, stride, format, quality, maxWidth, out, outW, outH);
    if (encRes == 0) {
        return 0;
    }
    if (format == kPng && maxWidth <= 0) {
        lodepng::State state;
        state.info_raw.colortype = stride == 4 ? LodePNGColorType::LCT_RGBA : LodePNGColorType::LCT_RGB;
        return lodepng::encode(out, packed, (unsigned)cropW, (unsigned)cropH, state) ? 2 : 0;
    }
    return encRes;
}

int Display::getRotation() {
    JNIEnv*env = GetJNIEnv();
    jint r = env->CallIntMethod(obj_,getRotationMethodID);
    return r;
}

void Display::injectToLua(lua_State *L) {
    luaL_Reg  method[] = {
            {"getBaseSize",getBaseSize},
            {"getBaseDensity",getBaseDensity},
            {"getBaseDirection",getBaseDirection},
            {"getRotation",getRotation},
            {"isChangeDirection",isChangeDirection},
            {"autoResetScreen",autoResetScreen},
            {"resetScreen",reset},
            {"updateScreen",update},
            {"keepScreen",keepDisplay},
            {"updateAndKeepScreen",updateAndKeepDisplay},
            {"saveScreen",save},
            {nullptr,nullptr}
    };
    lua_geti(L,LUA_REGISTRYINDEX,LUA_RIDX_GLOBALS);
    lua_pushlightuserdata(L,this);
    luaL_setfuncs(L,method,1);
    WrapCompareColorMethodContext s{};
    s.L = L;
    s.tableIndex = lua_absindex(L,-1);
    s.display = this;
    eachCompareColorMethodByUpData(compareColorWrapper, &s);
    lua_pop(L,1);
}


