package com.mcal.audio

internal expect fun platformAudioSessionDriver(changed: (AudioSessionState) -> Unit): AudioSessionDriver
