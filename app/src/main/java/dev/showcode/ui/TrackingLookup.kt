package dev.showcode.ui

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.showcode.R
import dev.showcode.core.LaunchOutcome
import dev.showcode.core.account.Platform
import dev.showcode.ui.onsite.PickupLookup

/** 已知来源时尝试打开平台入口。完整运单号可用于用户在平台内继续查找。 */
internal fun performTrackingLookup(
    context: Context,
    lookup: PickupLookup,
    onOpenPlatform: (Platform) -> LaunchOutcome,
) {
    val platform = lookup.platform ?: return
    lookup.trackingNumber?.let { copyText(context, it) }
    val feedback = trackingLookupFeedback(onOpenPlatform(platform)) ?: return
    val message = context.getString(feedback, platform.label)
    Toast.makeText(
        context,
        if (lookup.trackingNumber != null) context.getString(R.string.onsite_lookup_with_copy, message) else message,
        Toast.LENGTH_SHORT,
    ).show()
}

@StringRes
internal fun trackingLookupFeedback(outcome: LaunchOutcome): Int? = when (outcome) {
    LaunchOutcome.Opened -> null
    LaunchOutcome.OpenedHome -> R.string.onsite_lookup_opened_home
    LaunchOutcome.NotInstalled -> R.string.onsite_lookup_not_installed
    LaunchOutcome.Blocked, LaunchOutcome.NoTarget -> R.string.onsite_lookup_blocked
}

@Composable
internal fun trackingLookupHint(lookup: PickupLookup?, showSuffix: Boolean): String {
    val platform = lookup?.platform?.label
    return when {
        platform != null && showSuffix -> stringResource(R.string.onsite_lookup_suffix_platform, platform)
        platform != null -> stringResource(R.string.onsite_lookup_platform, platform)
        showSuffix -> stringResource(R.string.onsite_lookup_suffix)
        lookup?.trackingNumber != null -> stringResource(R.string.onsite_lookup_copy_only)
        else -> stringResource(R.string.onsite_no_code_body)
    }
}
