package com.mcal.audio

internal actual fun platformAudioSessionDriver(changed: (AudioSessionState) -> Unit): AudioSessionDriver = AndroidFocusDriver(changed)
