//
// Created by lizhi on 2024/5/30.
//

#ifndef AUTOLUA2_DEBUGSERVICE_H
#define AUTOLUA2_DEBUGSERVICE_H
#include <condition_variable>
#include <deque>
#include <thread>
#include "CommonService.h"
#include "hv/EventLoop.h"
#include "hv/TcpServer.h"
#include "hv/TcpClient.h"

class DebugService : public CommonService{
protected:
    void send(int type, const char* data, int length) override ;
    bool isRunning() override;
public:
    DebugService(RemoteServerInfo info,std::shared_ptr<RPCParser> parser,
                 std::shared_ptr<hv::EventLoop> loop);
    ~DebugService() override;
    bool init();
    void start();
    void stop();
    void setup(struct lua_State*L) override;
    using StateListener = std::function<void(ALEState state)>;
    void setStateListener(StateListener listener){
        stateListener_ = std::move(listener);
    }
    ALEState getState(){
        std::lock_guard<std::mutex> lock(mutex_);
        return state_;
    }
    using ScreenShotHandler = std::function<void(uint32_t format, uint32_t quality, uint32_t maxWidth,
                                                 std::vector<uint8_t>& out, uint32_t& outW, uint32_t& outH)>;
    using DumpNodeHandler = std::function<std::string(bool visibleOnly, std::string& outError)>;
    void onScreenShotRequest(ScreenShotHandler handler){
        screenShotListener_ = std::move(handler);
    }
    void onDumpNodeRequest(DumpNodeHandler handler){
        dumpNodeListener_ = std::move(handler);
    }
private:
    void onHandleOtherMessage(int type, const char* data, int length) override;
    void enqueueAuxTask(std::function<void()> task);
    void auxWorkerLoop();
    void stopAuxWorker();
    ScreenShotHandler screenShotListener_;
    DumpNodeHandler dumpNodeListener_;
    std::mutex auxMutex_;
    std::condition_variable auxCv_;
    std::deque<std::function<void()>> auxQueue_;
    bool auxStop_{false};
    std::thread auxThread_;
    std::shared_ptr<hv::EventLoop> loop_;
    std::mutex mutex_;
    ALEState state_;
    StateListener stateListener_;
    hv::TcpClientEventLoopTmpl<> client_;
    void notifyStateChange(ALEState state);
    void changeAndNotifyState(ALEState state);
    void onStart();
    static void onStop(std::shared_ptr<DebugService> self);
    void onConnect(const hv::SocketChannelPtr &channel);
    void onMessage(const hv::SocketChannelPtr &channel, hv::Buffer *buf);

    void sendAuthRequest();
    static int lPrint(lua_State*L);

};


#endif //AUTOLUA2_DEBUGSERVICE_H
