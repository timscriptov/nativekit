package com.mcal.di

/** close starts teardown; closeAndJoin also waits until the owned work has stopped. */
public interface SuspendCloseable : AutoCloseable, com.mcal.runtime.AsyncCloseable {
    override suspend fun closeAndJoin()
}
