package com.xiongzhipeng.enchron.nativemedia

interface NativeByteSourceCallback {
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
    fun isCancelled(): Boolean
}
