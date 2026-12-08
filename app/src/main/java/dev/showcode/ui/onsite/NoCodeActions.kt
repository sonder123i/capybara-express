package dev.showcode.ui.onsite

import dev.showcode.core.CodeKind
import dev.showcode.core.Parcel
import dev.showcode.core.account.Platform

/**
 * 平台来自记录的账号归属；承运商和取件点只描述物流与取件地点。
 * 平台已知时可以直接看订单，完整运单号则可以独立复制。
 */
internal data class PickupLookup(val platform: Platform?, val trackingNumber: String?)

internal fun pickupLookupFor(parcel: Parcel, isDemo: Boolean = false): PickupLookup? {
    if (parcel.codeKind == CodeKind.PICKUP && parcel.code.isNotBlank()) return null
    val accountId = if (isDemo) parcel.accountId?.removePrefix("demo-") else parcel.accountId
    val platform = Platform.of(accountId)
    val tracking = parcel.trackingNo?.trim()?.takeIf { it.isNotEmpty() }
    return if (platform != null || tracking != null) PickupLookup(platform, tracking) else null
}
