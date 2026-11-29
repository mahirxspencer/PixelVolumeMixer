package com.mahirxspencer.pixelvolumemixer;

import com.mahirxspencer.pixelvolumemixer.ActiveAudioApp;
import com.mahirxspencer.pixelvolumemixer.IVolumeMixerCallback;

interface IVolumeMixerService {
    void destroy() = 16777114;

    List<ActiveAudioApp> getActiveAudioApps() = 1;
    void setUidVolume(int uid, float volume) = 2;
    void setPackageVolume(String packageName, float volume) = 3;
    void registerCallback(IVolumeMixerCallback callback) = 4;
    void unregisterCallback(IVolumeMixerCallback callback) = 5;
    boolean setIgnoreAudioFocus(String packageName, boolean ignore) = 6;
    boolean isAudioFocusIgnored(String packageName) = 7;
}
