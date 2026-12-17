//
// Created by lizhi on 2024/7/3.
//

#include "NativeInputManager.h"

#include <linux/input.h>
#include <map>
#include <unistd.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <cstdlib>
#include <string>
#include <memory.h>
#include <algorithm>
#include <cmath>
#include "my_log.h"

//android key code to linux key code
std::map<int,int> createKeyMap(){
    std::map<int,int> keyMap;
    keyMap[3] = KEY_HOMEPAGE;
    keyMap[4] = KEY_BACK;
    keyMap[5] = KEY_PHONE;
    keyMap[6] = KEY_HANGUP_PHONE;
    keyMap[24] = KEY_VOLUMEUP;
    keyMap[25] = KEY_VOLUMEDOWN;
    keyMap[26] = KEY_POWER;
    keyMap[27] = KEY_CAMERA;
    keyMap[28] = KEY_CLEAR;
    keyMap[66] = KEY_ENTER;
    keyMap[67] = KEY_MENU;
    keyMap[82] = KEY_MENU;
    return keyMap;
}

void transportCoordinate(Display*display, int &x, int &y, int rotation) {
    int baseWidth = 0, baseHeight = 0;
    display->getScreenBaseSize(baseWidth, baseHeight);
    double width = display->width_;
    double height = display->height_;
    if (width <= 0 || height <= 0 || baseWidth <= 0 || baseHeight <= 0) {
        return;
    }
    const int ox = x;
    const int oy = y;
    if(rotation == 0){
        x = (int)std::round(ox * baseWidth / width);
        y = (int)std::round(oy * baseHeight / height);
    }else if(rotation == 1) {
        x = (int)std::round(baseWidth - 1 - (oy * baseWidth / height));
        y = (int)std::round(ox * baseHeight / width);
    }else if(rotation == 2){
        x = (int)std::round(baseWidth - 1 - (ox * baseWidth / width));
        y = (int)std::round(baseHeight - 1 - (oy * baseHeight / height));
    }else{
        x = (int)std::round(oy * baseWidth / height);
        y = (int)std::round(baseHeight - 1 - (ox * baseHeight / width));
    }
    x = std::max(0, std::min(baseWidth - 1, x));
    y = std::max(0, std::min(baseHeight - 1, y));
}

namespace autolua {
#define test_bit(bit,mask) (mask[(bit)/8] & (1 << ((bit)%8)))

    static bool isTouchDevice(int fd){
        unsigned char mask[ABS_MAX / 8 + 1]={0};
        return ioctl(fd, EVIOCGBIT(EV_ABS,sizeof(mask)), mask) >= 0 &&
               test_bit(ABS_MT_POSITION_X, mask) &&
               test_bit(ABS_MT_POSITION_Y, mask);
    }

    static void readKeys(int fd,std::unordered_set<int> & keys){
        unsigned char mask[KEY_MAX / 8 + 1];
        memset(mask,0,sizeof(mask));
        auto r = ioctl(fd,EVIOCGBIT(EV_KEY,sizeof(mask)),mask);
        if(r < 0) return;
        for(int i=0;i<KEY_MAX;i++){
            if(test_bit(i,mask)){
                keys.insert(i);
            }
        }
        std::string str;
        for (int key : keys) {
            str.append(std::to_string(key)).append(" ");
        }
        LOGI("fd %d keys %s",fd,str.c_str());
    }

    NativeInputManager::NativeInputManager(Display*display)
        :commonKeyMap_(createKeyMap()), display_(display) {
        char path[64];
        unsigned char mask[EV_MAX / 8 + 1]={0};
        for(int id = 0;id<255;id++){
            sprintf(path,"/dev/input/event%d",id);
            int fd = open(path,O_RDWR,0);
            if(fd < 0) continue;
            memset(mask, 0, sizeof(mask));
            ioctl(fd,EVIOCGBIT(0,sizeof(mask)),mask);
            if(test_bit(EV_ABS,mask) && isTouchDevice(fd)){
                if (screenDevice_.fd >= 0) {
                    close(screenDevice_.fd);
                }
                screenDevice_.fd = fd;
                input_absinfo absX{}, absY{};
                if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_X), &absX) == 0 && absX.maximum > absX.minimum) {
                    absMinX_ = absX.minimum;
                    absMaxX_ = absX.maximum;
                }
                if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_Y), &absY) == 0 && absY.maximum > absY.minimum) {
                    absMinY_ = absY.minimum;
                    absMaxY_ = absY.maximum;
                }
                LOGI("find touch device %s absX=[%d,%d] absY=[%d,%d]",path,absMinX_,absMaxX_,absMinY_,absMaxY_);
                readKeys(fd, screenDevice_.keys);
            }else if(test_bit(EV_KEY,mask)) {
                LOGI("find key device %s",path);
                keyDevice_.push_back({fd});
                readKeys(fd, keyDevice_.back().keys);
            }else{
                close(fd);
            }
        }
    }


#undef test_bit

    NativeInputManager::~NativeInputManager() {
        for(auto& device:keyDevice_){
            close(device.fd);
        }
        if(screenDevice_.fd >= 0){
            close(screenDevice_.fd);
        }
    }
    int writeInputEvent(int fd,int type,int code ,int value){
        input_event event{};
        event.type = type;
        event.code = code;
        event.value = value;
        event.time.tv_sec = 0;
        event.time.tv_usec = 0;
        gettimeofday(&event.time, nullptr);
        write(fd,&event,sizeof(event));
        return 0;
    }


    int NativeInputManager::syncPointer(autolua::Input::PointerState *pointerState) {
        auto fd = screenDevice_.fd;
        if (fd < 0) return 0;
        if(pointerState->id == -1){
            int id = newPointerId();
            if(id == -1){
                return 0;
            }
            pointerState->id = id;
        }
        if (pointerState->id < 0 || pointerState->id >= (int)touchDown_.size()) {
            return 0;
        }
        auto touchDown = touchDown_[pointerState->id];
        LOGD("touch down %d",touchDown);
        writeInputEvent(fd, EV_ABS, ABS_MT_SLOT, pointerState->id);
        if(!touchDown){
            int id = newTouchId();
            writeInputEvent(fd, EV_ABS, ABS_MT_TRACKING_ID, id);
        }
        const int rotation = display_->getRotation();
        int x = static_cast<int>(std::round(pointerState->x));
        int y = static_cast<int>(std::round(pointerState->y));
        transportCoordinate(display_, x, y, rotation);
        int baseWidth = 0, baseHeight = 0;
        display_->getScreenBaseSize(baseWidth, baseHeight);
        if (baseWidth > 1 && absMaxX_ > absMinX_) {
            x = absMinX_ + (int)std::round((double)x * (absMaxX_ - absMinX_) / (baseWidth - 1));
        }
        if (baseHeight > 1 && absMaxY_ > absMinY_) {
            y = absMinY_ + (int)std::round((double)y * (absMaxY_ - absMinY_) / (baseHeight - 1));
        }
        const bool swapped = (rotation == 1 || rotation == 3);
        const bool emitX = !touchDown || pointerState->hasFlag(PointerState::Target::kX) || (swapped && pointerState->hasFlag(PointerState::Target::kY));
        const bool emitY = !touchDown || pointerState->hasFlag(PointerState::Target::kY) || (swapped && pointerState->hasFlag(PointerState::Target::kX));
        if (emitX){
            writeInputEvent(fd, EV_ABS, ABS_MT_POSITION_X, x);
        }
        if (emitY){
            writeInputEvent(fd, EV_ABS, ABS_MT_POSITION_Y, y);
        }
        if(pointerState->hasFlag(PointerState::Target::kMajor)){
            writeInputEvent(fd, EV_ABS, ABS_MT_TOUCH_MAJOR, static_cast<int>(pointerState->major));
        }
        if(pointerState->hasFlag(PointerState::Target::kMinor)){
            writeInputEvent(fd, EV_ABS, ABS_MT_TOUCH_MINOR, static_cast<int>(pointerState->minor));
        }
        if(pointerState->hasFlag(PointerState::Target::kPressure)){
            writeInputEvent(fd, EV_ABS, ABS_MT_PRESSURE, static_cast<int>(pointerState->pressure));
        }
        if(!touchDown){
            writeInputEvent(fd, EV_KEY, BTN_TOUCH, 1);
            writeInputEvent(fd, EV_KEY, BTN_TOOL_FINGER, 1);
        }
        writeInputEvent(fd, EV_SYN, SYN_REPORT, 0);
        pointerState->clearFlag();
        touchDown_[pointerState->id] = true;
        return 1;
    }


    int NativeInputManager::releasePointer(int id) {
        auto deviceId = screenDevice_.fd;
        if (deviceId < 0 || id < 0 || id >= (int)touchDown_.size()) {
            return 0;
        }
        if(touchDown_[id]){
            touchDown_[id] = false;
            bool anyDown = false;
            for (bool down : touchDown_) {
                if (down) { anyDown = true; break; }
            }
            writeInputEvent(deviceId,EV_ABS,ABS_MT_SLOT,id);
            writeInputEvent(deviceId,EV_ABS,ABS_MT_TRACKING_ID,-1);
            if (!anyDown) {
                writeInputEvent(deviceId,EV_KEY,BTN_TOUCH,0);
                writeInputEvent(deviceId,EV_KEY,BTN_TOOL_FINGER,0);
            }
            writeInputEvent(deviceId,EV_SYN,SYN_REPORT,0);
        }
        return 1;
    }

    int NativeInputManager::keyDown(int key) {
        int code = -1;
        {
            auto it = commonKeyMap_.find(key);
            if(it != commonKeyMap_.end()){
                code = it->second;
            }else{
                return -1;
            }
        }
        if(keyDown_.find(code) != keyDown_.end()){
            return 0;
        }
        int fd = -1;
        if(screenDevice_.fd >= 0 && screenDevice_.keys.find(code) != screenDevice_.keys.end()) {
            fd = screenDevice_.fd;
        }else{
            for(auto& device:keyDevice_){
                if(device.keys.find(code) != device.keys.end()){
                    fd = device.fd;
                    break;
                }
            }
        }
        if(fd < 0){
            return -1;
        }
        writeInputEvent(fd,EV_KEY,code,1);
        writeInputEvent(fd,EV_SYN,SYN_REPORT,0);
        keyDown_[code] = fd;
        return 1;
    }

    int NativeInputManager::keyUp(int key) {
        auto mapIt = commonKeyMap_.find(key);
        if (mapIt == commonKeyMap_.end()) {
            return 0;
        }
        int code = mapIt->second;
        auto it = keyDown_.find(code);
        if(it == keyDown_.end()){
            return 0;
        }
        int fd = it->second;
        keyDown_.erase(it);
        writeInputEvent(fd,EV_KEY,code,0);
        writeInputEvent(fd,EV_SYN,SYN_REPORT,0);
        return 1;
    }

    void NativeInputManager::releaseAllDown() {
        for(auto& it:keyDown_){
            writeInputEvent(it.second,EV_KEY,it.first,0);
            writeInputEvent(it.second,EV_SYN,SYN_REPORT,0);
        }
        keyDown_.clear();

        for(int i=0; i < touchDown_.size(); i++){
            releasePointer(i);
        }
    }

    int NativeInputManager::newTouchId() {
        int id;
        while (true){
            id = touchId_++;
            if(id <= 0){
                id = 1;
            }
            break;
        }
        return id;
    }

    bool NativeInputManager::canInjectTouch() const {
        return screenDevice_.fd >= 0;
    }

    int NativeInputManager::newPointerId() {
        for(int i=0; i < touchDown_.size(); i++){
            if(!touchDown_[i])
                return i;
        }
        return -1;
    }
} // autolua