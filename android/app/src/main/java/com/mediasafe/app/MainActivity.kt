package com.mediasafe.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.ui.AppModel
import com.mediasafe.app.ui.AppTheme
import com.mediasafe.app.ui.CameraScreen
import com.mediasafe.app.ui.Dialogs
import com.mediasafe.app.ui.HideFromScreenshots
import com.mediasafe.app.ui.HomeScreen
import com.mediasafe.app.ui.InfoScreen
import com.mediasafe.app.ui.LockScreen
import com.mediasafe.app.ui.OptionsScreen
import com.mediasafe.app.ui.PapersScreen
import com.mediasafe.app.ui.Screen
import com.mediasafe.app.ui.SettingsScreen
import com.mediasafe.app.ui.SetupModel
import com.mediasafe.app.ui.SetupScreen
import com.mediasafe.app.ui.ShelfScreen
import com.mediasafe.app.ui.ViewerScreen
import com.mediasafe.app.ui.skin
import kotlinx.coroutines.delay

class MainActivity : FragmentActivity() {
    private val model: AppModel by viewModels()
    private val setup: SetupModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT))
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        (application as App).connect()
        setContent { Root() }
    }

    @Composable
    private fun Root() {
        val engine = model.engine
        val options by engine.options.state.collectAsStateWithLifecycle()
        val lock by engine.lock.state.collectAsStateWithLifecycle()
        val archives by engine.catalog.state.collectAsStateWithLifecycle()
        val signIn by engine.account.state.collectAsStateWithLifecycle()
        AppTheme(options.theme) { QuietKeyboard {
            // В отладочной сборке снимки нужны для проверки экранов.
            HideFromScreenshots(options.hideOnShots && !BuildConfig.DEBUG)
            Box(Modifier.fillMaxSize().background(skin.back)) {
                val known = archives
                when {
                    lock == LockState.LOCKED -> LockScreen(model, setup)
                    lock == LockState.EMPTY || model.savingKey || setup.isLinking || signIn !is SignIn.Ready && signIn !is SignIn.Loading || known != null && known.isEmpty() -> {
                        LaunchedEffect(lock, signIn) { if (setup.step.stage < 3 && signIn is SignIn.Ready) setup.again() }
                        SetupScreen(model, setup)
                    }
                    // Каталог открывается доли секунды.
                    known == null -> Unit
                    else -> {
                        BackHandler(model.screens.size > 1 || model.picked.isNotEmpty() || model.search != null) { model.back() }
                        when (val screen = model.screens.last()) {
                            Screen.Home -> HomeScreen(model, known)
                            is Screen.Shelf -> ShelfScreen(model, known, screen)
                            Screen.Camera -> CameraScreen(model, known)
                            is Screen.Info -> InfoScreen(model, known, screen)
                            Screen.Settings -> SettingsScreen(model)
                            is Screen.Options -> OptionsScreen(model, screen.page)
                            Screen.Papers -> PapersScreen(model)
                        }
                        model.viewing?.let { ViewerScreen(model, it) }
                    }
                }
                Dialogs(model)
                Notice()
                AskForNotices()
            }
        } }
    }

    /** Просит клавиатуру не запоминать набранное и не подсказывать его потом в других приложениях. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun QuietKeyboard(content: @Composable () -> Unit) = InterceptPlatformTextInput({ request, next ->
        next.startInputMethod { attributes -> request.createInputConnection(attributes).also { attributes.imeOptions = attributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING } }
    }, content)

    /** Об открытых видео напоминает уведомление, а на него с Android 13 нужно разрешение. */
    @Composable
    private fun AskForNotices() {
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
        LaunchedEffect(model.wantsNotices) {
            if (!model.wantsNotices) return@LaunchedEffect
            model.wantsNotices = false
            if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return@LaunchedEffect
            model.app.goingAway()
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Короткая надпись внизу, как в Telegram. */
    @Composable
    private fun Notice() {
        LaunchedEffect(model.notice) {
            if (model.notice.isEmpty()) return@LaunchedEffect
            delay(5000)
            model.notice = ""
        }
        Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
            AnimatedVisibility(model.notice.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
                Text(
                    model.notice, Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(20.dp, 0.dp, 20.dp, 78.dp).background(androidx.compose.ui.graphics.Color(0xE62B3036), RoundedCornerShape(10.dp)).padding(16.dp, 11.dp),
                    color = androidx.compose.ui.graphics.Color.White, fontSize = 14.5.sp,
                )
            }
        }
    }
}
