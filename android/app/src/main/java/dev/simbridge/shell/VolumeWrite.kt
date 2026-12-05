package dev.simbridge.shell

/** How a call's volume on one device is set. No Android classes. */
internal object VolumeWrite {
    /** AudioSystem's bits; a call uses one device. */
    private val bits = listOf(
        0x1 to Setting.VOICE_VOLUME_EARPIECE, 0x2 to Setting.VOICE_VOLUME_SPEAKER, 0x4 to Setting.VOICE_VOLUME_HEADSET, 0x8 to Setting.VOICE_VOLUME_HEADPHONES,
        0x4000000 to Setting.VOICE_VOLUME_USB_HEADSET, 0x4000 to Setting.VOICE_VOLUME_USB,
    )

    fun ofMask(mask: Int): Setting? = bits.singleOrNull { (bit, _) -> mask and bit != 0 && mask and 0x80000000.toInt() == 0 }?.second

    /** [device]: null where Android has no such call. False: there is no way now. Whether it was taken is for the caller to read. */
    fun write(index: Int, isInUse: Boolean, device: ((Int) -> Unit)?, read: () -> Int?, stream: (Int) -> Unit, pause: (Long) -> Unit): Boolean {
        if (device == null && !isInUse) return false
        if (device != null) {
            try {
                device(index)
            } catch (e: RuntimeException) {
                if (!isInUse) throw e
            } catch (e: ReflectiveOperationException) {
                if (!isInUse) throw e
            }
            if (!isInUse || read() == index) return true
            pause(LOOK_MS)
            if (read() == index) return true
        }
        stream(index)
        return true
    }

    private const val LOOK_MS = 5L
}
