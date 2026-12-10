package com.mcal.platform

import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Unavailability means the host cannot provide a capability, rather than user denial. */
public enum class PermissionStatus { Granted, Denied, NotDetermined, Unavailable }
public enum class SystemPermission { Notifications }

/** The recipient owns this source and must close it when finished. */
public interface PickedFile : RandomAccessSource {
    public val name: String
    public val mediaType: String?
}

public data class FilePickerOptions(
    public val multiple: Boolean = false,
    public val mediaTypes: List<String> = emptyList(),
)
public data class SystemNotification(public val title: String, public val body: String)

public class SystemServiceUnavailableException(message: String) : Exception(message)

/** A cancelled file selection returns an empty list. */
public interface SystemServices {
    /** Files are transferred to one collector, which must close each received source. */
    public val droppedFiles: Flow<PickedFile>
    public suspend fun requestPermission(permission: SystemPermission): PermissionStatus
    public suspend fun pickFiles(options: FilePickerOptions = FilePickerOptions()): List<PickedFile>
    public suspend fun notify(notification: SystemNotification)
    public fun openUrl(url: String)
}

internal object UnavailableSystemServices : SystemServices {
    override val droppedFiles: Flow<PickedFile> = emptyFlow()
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus = PermissionStatus.Unavailable
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> = unavailable()
    override suspend fun notify(notification: SystemNotification): Unit = unavailable()
    override fun openUrl(url: String): Unit = unavailable()
    private fun unavailable(): Nothing = throw SystemServiceUnavailableException("System service is unavailable in this host")
}
