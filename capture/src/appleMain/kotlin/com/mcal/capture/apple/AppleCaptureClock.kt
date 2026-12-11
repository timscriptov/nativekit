package com.mcal.capture.apple

/** Audio and video carry timestamps from one AVCaptureSession clock. A resumed segment starts
 * at the previous accepted sample end; the same removed gap applies to both tracks. Device
 * callbacks feed the earliest first A/V sample of each segment before appending either track.
 */
internal class AppleCaptureClock {
    private var origin:Long?=null
    private var removed=0L
    private var end=0L
    private var resume=false
    var paused=false
        private set
    val durationNanos:Long get()=end
    fun pause(value:Boolean) {
        if(paused==value)return
        paused=value
        if(!value)resume=true
    }
    fun beginSegment(firstTimestamp:Long) {
        val base=origin
        if(base==null){origin=firstTimestamp;resume=false;return}
        if(resume){
            val gap=(firstTimestamp-base-removed-end).coerceAtLeast(0L)
            removed=checkedAdd(removed,gap)
            resume=false
        }
    }
    fun timestamp(source:Long):Long? {
        if(paused)return null
        val base=origin ?: return null
        return (source-base-removed).takeIf { it>=0L }
    }
    fun accepted(timestamp:Long,duration:Long) {
        require(timestamp>=0&&duration>=0)
        end=maxOf(end,checkedAdd(timestamp,duration))
    }
    val removedNanos:Long get()=removed
    val originNanos:Long? get()=origin
}

private fun checkedAdd(left:Long,right:Long):Long {require(right>=0&&left<=Long.MAX_VALUE-right);return left+right}
