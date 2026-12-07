package com.mcal.nativekit.launcher

import kotlin.test.*

class AndroidPermissionQueueTest {
    @Test fun cancellingACallerKeepsItsAndroidDialogSlotUntilTheMatchingResult() {
        val queue = NativeKitPermissionQueue(); queue.active(true)
        queue.add(1, 1); queue.add(2, 3)
        val first = assertNotNull(queue.next()); first.code = 901
        queue.cancel(1)
        assertNull(queue.next()); assertNull(queue.complete(902))
        assertTrue(assertNotNull(queue.complete(901)).cancelled)
        val second = assertNotNull(queue.next()); assertEquals(2L, second.token)
        assertFalse(second.cancelled); assertEquals(3, second.mask)
    }
    @Test fun backgroundingCancelsWaitingWorkWithoutReusingAnOutstandingDialog() {
        val queue = NativeKitPermissionQueue(); queue.active(true)
        queue.add(7, 2); val current = assertNotNull(queue.next()); current.code = 44
        queue.add(8, 1)
        assertEquals(setOf(7L, 8L), queue.active(false).map { it.token }.toSet())
        assertTrue(queue.active(false).isEmpty())
        queue.active(true); queue.add(9, 2)
        assertNull(queue.next()); queue.complete(44)
        assertEquals(9L, queue.next()?.token)
    }
    @Test fun closedOrInvalidOwnersCannotQueueOrRevivePermissionRequests() {
        val queue = NativeKitPermissionQueue()
        assertFailsWith<IllegalStateException> { queue.add(1, 1) }
        queue.active(true)
        assertFailsWith<IllegalArgumentException> { queue.add(0, 1) }
        assertFailsWith<IllegalArgumentException> { queue.add(1, 4) }
        queue.add(1, 1)
        assertFailsWith<IllegalArgumentException> { queue.add(1, 2) }
        queue.cancel(1); assertNull(queue.next())
        queue.close(); queue.active(true)
        assertFailsWith<IllegalStateException> { queue.add(2, 1) }
    }
}
