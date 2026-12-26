package com.mediasafe.app

import android.content.Context
import com.mediasafe.app.telegram.TdLibrary
import com.mediasafe.app.telegram.TdTransport

@Suppress("UNUSED_PARAMETER")
fun telegramTransport(context: Context): TdTransport = TdLibrary
