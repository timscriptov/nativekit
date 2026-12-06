package com.mcal.io

import platform.Foundation.NSHomeDirectory

internal actual fun applicationDataRoot(): String = NSHomeDirectory() + "/Library/Application Support"
