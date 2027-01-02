package com.audipp.domain.device

internal data class UsbProductIds(val vendorId: Int, val productId: Int) {
    init { require(vendorId in 0..0xffff && productId in 0..0xffff) }
}

internal sealed interface VerifiedProfileIdentity {
    data class Component(val id: String) : VerifiedProfileIdentity {
        init { require(id.isNotBlank()) }
    }

    data class UsbSerial(val productIds: UsbProductIds, val hash: String) : VerifiedProfileIdentity {
        init { require(hash.isNotBlank()) }
    }
}

internal data class ProfileConnection(
    val id: String,
    val target: OutputTarget,
    val verifiedIdentity: VerifiedProfileIdentity? = null,
    val usbProductIds: UsbProductIds? = null,
    val manufacturer: String? = null,
    val product: String? = null,
) {
    init { require(id.isNotBlank()) }
}

internal enum class ProfileMatch { VERIFIED_IDENTITY, USER_MAPPING, MANUFACTURER_CANDIDATE }

internal data class ProfileSelection(val profileId: String, val presetId: String)

internal data class ConnectionProfileCandidate(
    val connectionId: String,
    val profileId: String,
    val presetId: String?,
    val match: ProfileMatch,
)

// 接続IDは観測ポートIDと別のため、呼出元が対応を確認できた場合だけ渡す。
internal data class ObservedProfileRoute(
    val connectionId: String,
    val routeId: String,
    val routeRevision: Long,
    val safetyRevision: Long,
) {
    init { require(connectionId.isNotBlank() && routeId.isNotBlank() && routeRevision >= 0 && safetyRevision >= 0) }
}

internal enum class ProfileApplicationBlock { ROUTE_UNCONFIRMED, SELECTION_REQUIRED, UNSUPPORTED }

internal sealed interface AutomaticProfileApplication {
    data class Unavailable(val reason: ProfileApplicationBlock) : AutomaticProfileApplication

    data class Eligible(
        val route: ObservedProfileRoute,
        val selection: ProfileSelection,
        val presetRevision: Long,
        val settings: AudioPresetSettings,
        val impulseResponseUri: String?,
    ) : AutomaticProfileApplication {
        fun complete(currentConfirmedRoute: ObservedProfileRoute?, result: ProfileApplicationResult) =
            if (currentConfirmedRoute == route) result else ProfileApplicationResult.STALE_ROUTE
    }
}

internal enum class ProfileApplicationResult { APPLIED, UNSUPPORTED, FAILED, TIMED_OUT, CANCELLED, STALE_ROUTE }

internal data class ConnectionProfileResolution(
    val candidates: List<ConnectionProfileCandidate>,
    val initialSelection: ConnectionProfileCandidate?,
    val automaticApplication: AutomaticProfileApplication,
)

internal fun resolveConnectionProfiles(
    connections: List<ProfileConnection>,
    components: List<DeviceComponent>,
    profiles: List<DeviceProfile>,
    confirmedMappings: Map<String, String> = emptyMap(),
    outputPriority: List<OutputTarget> = emptyList(),
    previousSelection: ProfileSelection? = null,
    observedRoute: ObservedProfileRoute? = null,
    confirmedRoute: ObservedProfileRoute? = null,
): ConnectionProfileResolution {
    val componentsById = components.associateBy { it.id }
    val identities = connections.mapNotNull { it.verifiedIdentity }.groupingBy { it }.eachCount()
    val matches = connections.flatMap { connection ->
        val identity = connection.verifiedIdentity?.takeIf { identities[it] == 1 }
        profiles.mapNotNull { profile ->
            val outputComponents = profile.components
                .filter { it.role == ComponentRole.PLAYER || it.role == ComponentRole.DAC }
                .mapNotNull { componentsById[it.componentId] }
            val match = when {
                outputComponents.any { connection.verifies(it, identity) } -> ProfileMatch.VERIFIED_IDENTITY
                confirmedMappings[connection.id] == profile.id -> ProfileMatch.USER_MAPPING
                outputComponents.any { connection.matchesProduct(it) } -> ProfileMatch.MANUFACTURER_CANDIDATE
                else -> return@mapNotNull null
            }
            MatchedConnectionProfile(connection, profile, match)
        }
    }.sortedWith(compareBy({ it.match }, {
        outputPriority.indexOf(it.connection.target).takeIf { index -> index >= 0 } ?: outputPriority.size
    }))

    val candidates = matches.flatMap { (connection, profile, match) ->
        profile.presets.map { ConnectionProfileCandidate(connection.id, profile.id, it.id, match) }
            .ifEmpty { listOf(ConnectionProfileCandidate(connection.id, profile.id, null, match)) }
    }
    val initialSelection = previousSelection?.let { selection ->
        candidates.singleOrNull { it.profileId == selection.profileId && it.presetId == selection.presetId }
    }
    val automaticApplication = if (observedRoute == null || observedRoute != confirmedRoute) {
        AutomaticProfileApplication.Unavailable(ProfileApplicationBlock.ROUTE_UNCONFIRMED)
    } else {
        // 表示順や前回選択は、現在の経路を確認できた根拠にならない。
        val verified = matches.singleOrNull {
            it.connection.id == observedRoute.connectionId && it.match == ProfileMatch.VERIFIED_IDENTITY
        }
        val preset = verified?.profile?.presets?.singleOrNull()
        when {
            verified == null || preset == null ->
                AutomaticProfileApplication.Unavailable(ProfileApplicationBlock.SELECTION_REQUIRED)
            preset.settings.outputTarget?.let { it != verified.connection.target } == true ->
                AutomaticProfileApplication.Unavailable(ProfileApplicationBlock.UNSUPPORTED)
            else -> AutomaticProfileApplication.Eligible(
                observedRoute, ProfileSelection(verified.profile.id, preset.id), preset.revision,
                preset.settings.copy(outputTarget = null), preset.impulseResponseUri,
            )
        }
    }
    return ConnectionProfileResolution(candidates, initialSelection, automaticApplication)
}

private data class MatchedConnectionProfile(
    val connection: ProfileConnection,
    val profile: DeviceProfile,
    val match: ProfileMatch,
)

private fun ProfileConnection.verifies(component: DeviceComponent, identity: VerifiedProfileIdentity?) =
    when (identity) {
        is VerifiedProfileIdentity.Component -> target != OutputTarget.USB && identity.id == component.id
        is VerifiedProfileIdentity.UsbSerial -> target == OutputTarget.USB &&
            identity.productIds == usbProductIds && identity.hash == component.usbSerialHash &&
            identity.productIds.vendorId == component.vendorId?.value &&
            identity.productIds.productId == component.productId?.value
        null -> false
    }

private fun ProfileConnection.matchesProduct(component: DeviceComponent): Boolean {
    if (usbProductIds != null) {
        val vendor = component.vendorId?.value
        val product = component.productId?.value
        if ((vendor != null && vendor != usbProductIds.vendorId) ||
            (product != null && product != usbProductIds.productId)) return false
        if (vendor != null && product != null) return true
    }
    return !manufacturer.isNullOrBlank() && !product.isNullOrBlank() &&
        manufacturer.equals(component.manufacturer?.value, ignoreCase = true) &&
        product.equals(component.product?.value, ignoreCase = true)
}
