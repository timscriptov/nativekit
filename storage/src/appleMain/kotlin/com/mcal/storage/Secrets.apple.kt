package com.mcal.storage
internal actual fun openSecretDriver(applicationId: String): SecretDriver = openPosixSecretDriver(applicationId)
