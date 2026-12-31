package com.mediasafe.app

import android.content.Context
import com.mediasafe.app.telegram.TdLibrary
import com.mediasafe.app.telegram.TdTransport
import com.mediasafe.app.upload.GitHub
import com.mediasafe.app.work.Web

@Suppress("UNUSED_PARAMETER")
fun telegramTransport(context: Context): TdTransport = TdLibrary

fun releaseWeb(@Suppress("UNUSED_PARAMETER") context: Context): Web = GitHub
