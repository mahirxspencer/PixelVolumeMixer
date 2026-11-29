package com.mahirxspencer.pixelvolumemixer;

import com.mahirxspencer.pixelvolumemixer.ActiveAudioApp;

interface IVolumeMixerCallback {
    oneway void onActiveAudioAppsChanged(in List<ActiveAudioApp> apps);
}
