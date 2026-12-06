package com.mcal.localization
// Catalogs are fetched and installed before any ViewModel is created.
internal actual fun readStringResource(directory:String?,name:String):String?=null

private fun browserOffset(value:Double):Int=kotlin.js.js("-new Date(value).getTimezoneOffset()")
public actual fun utcOffsetMinutes(epochMillis:Long):Int=browserOffset(epochMillis.toDouble())
