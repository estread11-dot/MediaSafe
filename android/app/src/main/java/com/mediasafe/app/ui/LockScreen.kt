package com.mediasafe.app.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.crypto.RecoveryKey
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.telegram.SignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Экран замка. Пока архив заперт, в приложении нет ни миниатюр, ни названий. */
@Composable
fun LockScreen(model: AppModel, setup: SetupModel) {
    val engine = model.engine
    val activity = LocalActivity.current as? FragmentActivity
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val waiting by engine.outbox.state.collectAsStateWithLifecycle()
    val signIn by engine.account.state.collectAsStateWithLifecycle()
    var asked by remember { mutableStateOf(false) }

    val byFinger = { activity?.let { Finger.unlock(it, engine.lock) { problem -> error = problem.orEmpty() } } }
    // Спрашиваем палец сами, но один раз: если пользователь отказался, он хочет ввести пароль.
    LifecycleResumeEffect(Unit) {
        if (!asked && engine.lock.hasFinger) {
            asked = true
            byFinger()
        }
        onPauseOrDispose { }
    }

    val open = {
        if (!busy && password.isNotEmpty()) scope.launch {
            busy = true
            error = ""
            try {
                // Проверка пароля нарочно небыстрая: так его труднее подобрать.
                if (!withContext(Dispatchers.Default) { engine.lock.unlock(password) }) {
                    error = "Пароль не подошёл."
                    password = ""
                }
            } catch (e: IOException) {
                // Дело не в пароле, и сказать надо именно об этом.
                ErrorLog.write("Замок", e)
                error = Messages.of(e)
            }
            busy = false
        }
        Unit
    }
    Backdrop {
        Logo(96.dp)
        Text("МедиаСейф", color = skin.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Note("Архив заперт")
        SecretField(password, "Пароль архива", enabled = !busy, onDone = open) { password = it }
        ErrorText(error)
        MainButton("Открыть", busy = busy, onClick = open)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (engine.lock.hasFinger) TextAction("Открыть отпечатком") { byFinger() }
        TextAction("Забыли пароль?") {
            model.ask(
                Dialog.Question(
                    "Забыли пароль?",
                    "Пароль не хранится нигде, поэтому восстановить его не может никто.\n\nЕсли архив есть и на другом устройстве, откройте его там и сохраните новый ключ восстановления. " +
                        "Потом нажмите «Отвязать архив» и начните на этом телефоне заново с этим ключом.\n\nФайлы в Telegram никуда не денутся, но без ключа и пароля их не откроет никто, даже вы.",
                    "Отвязать архив", danger = true,
                ) {
                    withContext(Dispatchers.IO) { engine.lock.setAside() }
                    setup.again()
                },
            )
        }
        if (waiting.isNotEmpty()) Note(
            if (signIn is SignIn.Ready || signIn is SignIn.Loading) "Отправка идёт и при запертом архиве. Осталось: ${Words.files(waiting.size)}."
            else "Ждёт отправки: ${Words.files(waiting.size)}. Чтобы они ушли, откройте архив и войдите в Telegram.",
            Modifier.padding(top = 4.dp), align = TextAlign.Center,
        )
    }
    LaunchedEffect(Unit) { model.app.connect() }
}

/** Ключ — это одна строка. Если выбрали огромный чужой файл, читать его целиком незачем. */
fun readSmall(context: Context, uri: Uri): String? = try {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val data = ByteArray(4096)
        var size = 0
        while (size < data.size) size += input.read(data, size, data.size - size).takeIf { it > 0 } ?: break
        String(data, 0, size)
    }
} catch (e: IOException) {
    ErrorLog.write("Файл с ключом", e)
    ""
} catch (e: SecurityException) {
    ErrorLog.write("Файл с ключом", e)
    ""
}

/**
 * Записывает ключ восстановления и читает его обратно. Сказать «сохранено» можно, только увидев это своими
 * глазами: пустой файл обнаружился бы в тот день, когда сломается телефон.
 */
fun saveRecovery(context: Context, uri: Uri, text: String): Boolean {
    // Пока было открыто системное окно, Android мог закрыть приложение, и записывать стало нечего.
    val good = RecoveryKey.looks(text) && try {
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
        readSmall(context, uri)?.trim() == text.trim()
    } catch (e: Exception) {
        ErrorLog.write("Запись ключа", e)
        false
    }
    if (!good) try {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } catch (_: Exception) {
        // Убрать пустышку разрешает не каждое хранилище.
    }
    return good
}
