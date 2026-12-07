/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <binder/IBinder.h>
#include <binder/IServiceManager.h>

#include <chrono>
#include <functional>
#include <mutex>

namespace android {

class AthensFrameMasterRepaint final : public IBinder::DeathRecipient {
public:
    explicit AthensFrameMasterRepaint(std::function<void()> requestRepaint);
    ~AthensFrameMasterRepaint() override;

    void start();
    bool shouldRepaint();
    void clear();

private:
    class Callback;
    class ServiceRegistration;

    void binderDied(const wp<IBinder>& who) override;
    void connect(const sp<IBinder>& service);
    void onSwitching(const wp<IBinder>& source, int32_t scene, bool entering);

    const std::function<void()> mRequestRepaint;
    sp<IServiceManager::LocalRegistrationCallback> mRegistration;
    bool mSubscribed = false;

    std::mutex mMutex;
    sp<IBinder> mService;
    sp<IBinder> mCallback;
    int32_t mActiveScene = 0;
    bool mInitialRepaintPending = false;
    std::chrono::steady_clock::time_point mDeadline;
};

} // namespace android
