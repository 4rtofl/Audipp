package com.audipp.ui.settings

import com.audipp.data.export.ExportBundle
import com.audipp.data.export.ExportOutcome
import com.audipp.data.export.UserDataStore
import com.audipp.data.export.writeUserData
import com.audipp.domain.export.ImportPlan
import com.audipp.domain.export.ImportRejection
import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.UserDataDecoding
import com.audipp.domain.export.UserDataDocument
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

sealed interface DataTransferState {
    data object Idle : DataTransferState
    /** 反映の途中で止めると保管先ごとに確定済みの分と残りに分かれるため、反映中は取消せない。 */
    data class Working(val cancellable: Boolean) : DataTransferState
    data object Cancelled : DataTransferState

    /** 書き出す内容を事前表示している。書き出しは、この内容をそのまま書く。 */
    data class ExportReady(val bundle: ExportBundle) : DataTransferState
    data object Exported : DataTransferState
    data object ExportTooLarge : DataTransferState
    data object ExportFailed : DataTransferState

    /** 読み込んだファイルは検査を通っている。反映する内容を事前表示している。 */
    data class ImportReady(val document: UserDataDocument, val plan: ImportPlan) : DataTransferState
    data class Imported(val plan: ImportPlan) : DataTransferState
    data class Rejected(val reason: ImportRejection) : DataTransferState
    data object ReadFailed : DataTransferState
    data object ImportFailed : DataTransferState
}

class DataTransferController(private val store: UserDataStore) {
    private val mutableState = MutableStateFlow<DataTransferState>(DataTransferState.Idle)
    val state: StateFlow<DataTransferState> = mutableState.asStateFlow()

    suspend fun prepareExport() = run(DataTransferState.ExportFailed) {
        DataTransferState.ExportReady(store.collect())
    }

    /** [DataTransferState.ExportReady] で見せた内容を書く。 */
    suspend fun export(open: () -> OutputStream, discard: () -> Unit) {
        val ready = mutableState.value as? DataTransferState.ExportReady ?: return
        run(DataTransferState.ExportFailed) {
            when (withContext(Dispatchers.IO) { writeUserData(ready.bundle.document, open, discard) }) {
                ExportOutcome.WRITTEN -> DataTransferState.Exported
                ExportOutcome.TOO_LARGE -> DataTransferState.ExportTooLarge
            }
        }
    }

    /** 検査に通らないファイルは、端末内のデータに触れずに拒否する。 */
    suspend fun read(open: () -> InputStream) = run(DataTransferState.ReadFailed) {
        when (val decoded = withContext(Dispatchers.IO) { open().use(UserDataCodec::decode) }) {
            is UserDataDecoding.Rejected -> DataTransferState.Rejected(decoded.reason)
            is UserDataDecoding.Accepted ->
                DataTransferState.ImportReady(decoded.document, store.preview(decoded.document))
        }
    }

    suspend fun import() {
        val ready = mutableState.value as? DataTransferState.ImportReady ?: return
        run(DataTransferState.ImportFailed, cancellable = false) {
            // 保管先ごとに確定する反映は、画面が閉じても途中で止めない。
            DataTransferState.Imported(withContext(NonCancellable) { store.apply(ready.document) })
        }
    }

    private suspend fun run(
        failure: DataTransferState,
        cancellable: Boolean = true,
        block: suspend () -> DataTransferState,
    ) {
        mutableState.value = DataTransferState.Working(cancellable)
        mutableState.value = try {
            block()
        } catch (error: CancellationException) {
            mutableState.value = DataTransferState.Cancelled
            throw error
        } catch (error: Exception) {
            failure
        }
    }
}
