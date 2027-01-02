package com.audipp.domain.device

import com.audipp.domain.model.EvidenceLevel
import com.audipp.domain.model.Measured
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ConnectionProfilesTest {
    private val ids = UsbProductIds(0x1234, 0x5678)
    private val first = ProfileConnection("接続A", OutputTarget.USB, usbProductIds = ids)
    private val second = first.copy(id = "接続B")
    private val dac = DeviceComponent(
        kind = ComponentKind.DAC,
        id = "DAC-A",
        manufacturer = measured("メーカー"),
        product = measured("製品"),
        vendorId = measured(ids.vendorId),
        productId = measured(ids.productId),
        usbSerialHash = "固定ハッシュA",
    )
    private val otherDac = dac.copy(id = "DAC-B", usbSerialHash = "固定ハッシュB")
    private val preset = AudioPreset(id = "設定", displayName = "普段用", revision = 3)
    private val profile = DeviceProfile(
        id = "組合せA", displayName = "組合せA", createdAtEpochMs = 0,
        components = listOf(ProfileComponent(dac.id, ComponentRole.DAC)), presets = listOf(preset),
    )
    private val otherProfile = profile.copy(id = "組合せB", components = listOf(ProfileComponent(otherDac.id, ComponentRole.DAC)))
    private val verified = first.copy(verifiedIdentity = VerifiedProfileIdentity.UsbSerial(ids, requireNotNull(dac.usbSerialHash)))
    private val observed = ObservedProfileRoute(first.id, "観測ポート", routeRevision = 1, safetyRevision = 2)
    private val selection = ProfileSelection(profile.id, preset.id)

    @Test
    fun `確認済み識別と本人マッピングとメーカー候補の順に提示する`() {
        val thirdDac = dac.copy(id = "DAC-C", usbSerialHash = null)
        val third = profile.copy(id = "組合せC", components = listOf(ProfileComponent(thirdDac.id, ComponentRole.DAC)))
        val result = resolveConnectionProfiles(
            listOf(verified), listOf(dac, otherDac, thirdDac), listOf(third, otherProfile, profile),
            confirmedMappings = mapOf(first.id to otherProfile.id), observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(listOf(profile.id, otherProfile.id, third.id), result.candidates.map { it.profileId })
        assertEquals(ProfileMatch.entries, result.candidates.map { it.match })
        assertEquals(selection, (result.automaticApplication as AutomaticProfileApplication.Eligible).selection)
    }

    @Test
    fun `同型二台の接続IDを混同せず再接続時は本人に選択を求める`() {
        val components = listOf(dac, otherDac)
        val profiles = listOf(profile, otherProfile)
        val mapping = mapOf(first.id to profile.id)
        val live = resolveConnectionProfiles(
            listOf(first.copy(verifiedIdentity = VerifiedProfileIdentity.Component(dac.id)), second), components, profiles,
            confirmedMappings = mapping, previousSelection = selection, observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(4, live.candidates.size)
        assertEquals(ConnectionProfileCandidate(first.id, profile.id, preset.id, ProfileMatch.USER_MAPPING), live.candidates.first())
        assertEquals(3, live.candidates.count { it.match == ProfileMatch.MANUFACTURER_CANDIDATE })
        assertNull(live.initialSelection)
        assertEquals(unavailable(ProfileApplicationBlock.SELECTION_REQUIRED), live.automaticApplication)

        val reconnected = first.copy(id = "再接続A")
        val newRoute = observed.copy(connectionId = reconnected.id, routeRevision = 2)
        val result = resolveConnectionProfiles(
            listOf(reconnected), components, profiles, confirmedMappings = mapping, previousSelection = selection,
            observedRoute = newRoute, confirmedRoute = newRoute,
        )
        assertEquals(listOf(ProfileMatch.MANUFACTURER_CANDIDATE, ProfileMatch.MANUFACTURER_CANDIDATE),
            result.candidates.map { it.match })
        assertEquals(reconnected.id, result.initialSelection?.connectionId)
        assertEquals(unavailable(ProfileApplicationBlock.SELECTION_REQUIRED), result.automaticApplication)
    }

    @Test
    fun `同じ確認済み識別を複数接続が返したときは自動確定しない`() {
        val result = resolveConnectionProfiles(
            listOf(verified, verified.copy(id = second.id)), listOf(dac), listOf(profile),
            observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(2, result.candidates.size)
        assertEquals(setOf(ProfileMatch.MANUFACTURER_CANDIDATE), result.candidates.map { it.match }.toSet())
        assertEquals(unavailable(ProfileApplicationBlock.SELECTION_REQUIRED), result.automaticApplication)
    }

    @Test
    fun `同じ機器の複数の組合せや設定は前回選択があっても本人に確定を求める`() {
        val extraProfile = profile.copy(id = "組合せC", presets = emptyList())
        val extraPreset = profile.copy(presets = listOf(preset, preset.copy(id = "別設定")))
        for (profiles in listOf(listOf(profile, extraProfile), listOf(extraPreset))) {
            val result = resolveConnectionProfiles(
                listOf(verified), listOf(dac), profiles, previousSelection = selection,
                observedRoute = observed, confirmedRoute = observed,
            )
            assertEquals(2, result.candidates.size)
            assertEquals(preset.id, result.initialSelection?.presetId)
            assertEquals(unavailable(ProfileApplicationBlock.SELECTION_REQUIRED), result.automaticApplication)
        }
    }

    @Test
    fun `出力優先順は表示だけに反映し確認した経路の適用判定を変えない`() {
        val speaker = ProfileConnection("スピーカー接続", OutputTarget.SPEAKER, VerifiedProfileIdentity.Component(otherDac.id))
        val result = resolveConnectionProfiles(
            listOf(verified, speaker), listOf(dac, otherDac), listOf(profile, otherProfile),
            outputPriority = listOf(OutputTarget.SPEAKER), observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(listOf(speaker.id, first.id, first.id), result.candidates.map { it.connectionId })
        assertEquals(observed, (result.automaticApplication as AutomaticProfileApplication.Eligible).route)
    }

    @Test
    fun `経路と音量の確認が現在の観測に一致した場合だけ音量を除いた設定を返す`() {
        val settings = AudioPresetSettings(outputTarget = OutputTarget.USB, outputMode = OutputMode.STANDARD)
        val loud = VolumeSettings(digitalGainDb = 0.0, androidVolumeStep = 15, hardwareVolume = 100.0, muted = false)
        val saved = profile.copy(presets = listOf(preset.copy(settings = settings, initialVolume = loud,
            defaultVolume = loud, safeVolume = loud, physicalGainNote = "高ゲイン")))
        for (confirmation in listOf(null, observed.copy(routeRevision = 0), observed.copy(safetyRevision = 1))) {
            val result = resolveConnectionProfiles(
                listOf(verified), listOf(dac), listOf(saved), observedRoute = observed, confirmedRoute = confirmation,
            )
            assertEquals(unavailable(ProfileApplicationBlock.ROUTE_UNCONFIRMED), result.automaticApplication)
        }
        val result = resolveConnectionProfiles(
            listOf(verified), listOf(dac), listOf(saved), observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(AutomaticProfileApplication.Eligible(observed, selection, preset.revision,
            settings.copy(outputTarget = null), null), result.automaticApplication)
    }

    @Test
    fun `適用先の不一致を拒否し失敗と古い応答を結果で区別する`() {
        val incompatible = profile.copy(presets = listOf(preset.copy(settings = AudioPresetSettings(outputTarget = OutputTarget.WIRED))))
        val result = resolveConnectionProfiles(
            listOf(verified), listOf(dac), listOf(incompatible), observedRoute = observed, confirmedRoute = observed,
        )
        assertEquals(unavailable(ProfileApplicationBlock.UNSUPPORTED), result.automaticApplication)

        val request = resolveConnectionProfiles(
            listOf(verified), listOf(dac), listOf(profile), observedRoute = observed, confirmedRoute = observed,
        ).automaticApplication as AutomaticProfileApplication.Eligible
        for (outcome in ProfileApplicationResult.entries) {
            assertEquals(outcome, request.complete(observed, outcome))
            assertEquals(ProfileApplicationResult.STALE_ROUTE, request.complete(null, outcome))
        }
        assertEquals(ProfileApplicationResult.STALE_ROUTE,
            request.complete(observed.copy(connectionId = second.id), ProfileApplicationResult.APPLIED))
        assertEquals(ProfileApplicationResult.STALE_ROUTE,
            request.complete(observed.copy(safetyRevision = 3), ProfileApplicationResult.APPLIED))
        assertEquals(observed, request.route)
    }

    @Test
    fun `機器情報の欠損を一致とみなさず製品IDが矛盾する場合は名前で補わない`() {
        val names = first.copy(usbProductIds = null, manufacturer = "メーカー", product = "製品")
        val result = resolveConnectionProfiles(
            listOf(names, names.copy(id = second.id, usbProductIds = ids.copy(productId = ids.productId + 1)),
                names.copy(id = "不明", product = null)), listOf(dac), listOf(profile),
        )
        assertEquals(listOf(ConnectionProfileCandidate(first.id, profile.id, preset.id, ProfileMatch.MANUFACTURER_CANDIDATE)),
            result.candidates)
        assertThrows(IllegalArgumentException::class.java) { UsbProductIds(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { ObservedProfileRoute(first.id, "", 0, 0) }
    }

    private fun unavailable(reason: ProfileApplicationBlock) = AutomaticProfileApplication.Unavailable(reason)

    private fun <T> measured(value: T) = Measured(value, EvidenceLevel.SOURCE, "固定データ", 0)
}
