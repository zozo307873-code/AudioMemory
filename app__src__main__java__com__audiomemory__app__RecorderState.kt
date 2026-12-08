package com.audiomemory.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class RecStatus { IDLE, RECORDING, PAUSED }

/** حالة التسجيل المشتركة بين الخدمة والواجهة (نفس العملية فقط). */
object RecorderState {
    var status by mutableStateOf(RecStatus.IDLE)
    var sessionMs by mutableLongStateOf(0L)
    var error by mutableStateOf<String?>(null)
}
