package com.mcal.navigation

import kotlinx.serialization.KSerializer

public class ResultKey<T>(public val name: String, public val serializer: KSerializer<T>) {
    init {
        require(name.isNotBlank())
    }
}
