package dev.hermeskotlin.android.notify

import android.os.Build
import dev.hermeskotlin.android.audio.PlaybackCaptureController
import dev.hermeskotlin.android.audio.PlaybackCapturePanel
import dev.hermeskotlin.android.audio.PlaybackRecordingStore
import dev.hermeskotlin.android.phone.AndroidPhoneTools
import dev.hermeskotlin.android.phone.ChatTargets
import dev.hermeskotlin.android.phone.Geofences
import dev.hermeskotlin.android.security.BiometricGuard
import dev.hermeskotlin.android.shizuku.ShizukuManager
import dev.hermeskotlin.android.shizuku.ShizukuScreenExecutor
import dev.hermeskotlin.android.solum.NotifSpoolDrainer
import dev.hermeskotlin.android.solum.TwinAlarmScheduler
import dev.hermeskotlin.android.vscreen.AndroidVScreenToolHandler
import dev.hermeskotlin.core.phone.CallOpeners
import dev.hermeskotlin.core.phone.WatchedPlaces
import dev.hermeskotlin.core.schedule.ScheduleAlarmSync
import dev.hermeskotlin.core.schedule.ScheduleSpoolDrainer
import dev.hermeskotlin.core.vscreen.NativeShizukuBridge
import dev.hermeskotlin.core.vscreen.PhoneControlGuard
import dev.hermeskotlin.android.phone.PhoneConfirmations
import dev.hermeskotlin.android.push.PushListener
import dev.hermeskotlin.core.phone.PhoneToolRunner
import dev.hermeskotlin.core.phone.PhoneToolsBridge
import dev.hermeskotlin.core.phone.quietNow
import dev.hermeskotlin.core.settings.SettingsStore
import java.time.LocalTime
import dev.hermeskotlin.android.push.PushStore
import dev.hermeskotlin.core.inbox.InboxApi
import dev.hermeskotlin.core.inbox.InboxNotices
import dev.hermeskotlin.core.push.PushKeys
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.phone.CallSessionHost
import dev.hermeskotlin.core.voice.ReadAloudKeepAlive
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.ui.calls.PhoneCallModel
import dev.hermeskotlin.ui.phonecontrol.PlaybackCaptureContent
import java.io.File
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.bind
import org.koin.dsl.module

val notifyModule = module {
    single { AppVisibility(androidApplication()) }
    single { PlaybackRecordingStore(File(androidContext().noBackupFilesDir, "playback-recordings")) }
    single { PlaybackCaptureController(androidContext(), get(), get(), get(), get(), get()) }
    single<PlaybackCaptureContent> { PlaybackCapturePanel(get(), get()) }
    single {
        val koin = getKoin()
        // A voice chat or a call already on has you: a question there is asked on it, and
        // one elsewhere waits as a notification, not rung over it.
        ChatNotifications(androidContext(), get()).apply {
            voiceOn = { koin.get<VoiceCallKeeper>().holding || koin.get<CallSessionHost>().onCall }
            quietUntil = {
                val now = LocalTime.now()
                koin.get<SettingsStore>().settings.value?.takeIf { it.quietNow(now.hour * 60 + now.minute) }?.quietUntil
            }
        }
    } bind InboxNotices::class
    single { CallOpeners() }
    single { RequestAnswers(get(), get(), get(), get(), get()) }
    single { VoiceCallKeeper(androidContext()) } bind VoiceKeepAlive::class
    single { ReadAloudKeeper(androidContext()) } bind ReadAloudKeepAlive::class
    single { ChatNotifier(androidContext(), get(), get(), get(), get(), get(), get(), get(), get<CallSessionHost>().busy) }
    single { BotNotifier(androidContext(), get(), get(), get(), get(), get(), get(), get(), get()) }
    single { RoomNotifier(get(), get(), get(), get(), get(), get()) }
    single { PushStore(androidContext()) } bind PushKeys::class
    single { InboxApi(get(), get()) }
    single { PushListener(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    single { PushSetup(get(), get(), get(), get(), get(), get(), deviceName = { Build.MODEL ?: "Android phone" }) }
    single(createdAtStart = true) { BiometricGuard(androidApplication()) } bind PhoneControlGuard::class
    single { ShizukuManager(androidContext()) }
    single { ShizukuScreenExecutor(androidContext(), get()) } bind NativeShizukuBridge::class
    single { AndroidVScreenToolHandler(get()) }
    single { TwinAlarmScheduler(androidContext()) } bind ScheduleAlarmSync::class
    single { NotifSpoolDrainer(androidContext(), get(), get(), get()) } bind ScheduleSpoolDrainer::class
    single { PhoneConfirmations(androidContext()) }
    single { Geofences(androidContext(), get(), get()) } bind WatchedPlaces::class
    single { ChatTargets(get(), get(), get(), get()) }
    single { AndroidPhoneTools(androidContext(), get(), get(), get(), get(), get()) } bind PhoneToolRunner::class
    single { PhoneToolsBridge(get(), get(), get(), get(), get(), get(), get(), get(), deviceName = { Build.MODEL ?: "Android phone" }, vscreenController = get()) }
    viewModelOf(::PhoneCallModel)
}
