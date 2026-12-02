package com.audipp.ui.settings

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.audipp.data.db.libraryDatabase
import com.audipp.data.device.DeviceProfileStore
import com.audipp.data.export.UserDataStore
import com.audipp.data.preferences.preferenceStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 画面の回転や Activity の再生成で、書き出し・読み込みの状態と実行中の処理を失わないために保持する。 */
class DataTransferViewModel(application: Application) : AndroidViewModel(application) {
    private val devices = DeviceProfileStore.open(application)
    private val controller = DataTransferController(
        UserDataStore(application.libraryDatabase, devices, application.preferenceStore),
    )
    private var job: Job? = null
    private val resolver = application.contentResolver
    val state = controller.state

    fun prepareExport() = start { controller.prepareExport() }

    fun export(uri: Uri) = start {
        controller.export(
            open = { checkNotNull(resolver.openOutputStream(uri, "wt")) },
            // 途中までのファイルを残さない。消せなくても元の失敗の通知を優先する。
            discard = { runCatching { DocumentsContract.deleteDocument(resolver, uri) } },
        )
    }

    fun read(uri: Uri) = start { controller.read { checkNotNull(resolver.openInputStream(uri)) } }

    fun import() = start { controller.import() }

    fun cancel() {
        if ((state.value as? DataTransferState.Working)?.cancellable == true) job?.cancel()
    }

    private fun start(block: suspend () -> Unit) {
        job = viewModelScope.launch { block() }
    }

    /** 反映の途中なら、完了を待ってから保管先を閉じる。 */
    override fun onCleared() {
        val running = job?.takeIf { !it.isCompleted } ?: return devices.close()
        running.invokeOnCompletion { devices.close() }
    }
}
