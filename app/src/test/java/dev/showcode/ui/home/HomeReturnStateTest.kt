package dev.showcode.ui.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.showcode.core.groupByPoint
import dev.showcode.data.DemoData
import dev.showcode.ui.theme.ShowCodeTheme
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class HomeReturnStateTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `返回首页恢复搜索筛选与列表位置`() {
        val now = 1_700_000_000_000L
        val parcel = DemoData.parcels(now).first()
        val groups = groupByPoint(
            (1..18).map { index ->
                parcel.copy(
                    id = index.toLong(),
                    pointKey = "station-$index",
                    pointName = "北门驿站 $index",
                    receivedAt = now,
                )
            },
            now,
        )
        var homeVisible by mutableStateOf(true)
        lateinit var list: LazyListState
        lateinit var scroll: () -> Unit
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            val listState = rememberLazyListState()
            val scope = rememberCoroutineScope()
            SideEffect {
                list = listState
                scroll = { scope.launch { listState.scrollToItem(8, 17) } }
            }
            ShowCodeTheme(darkTheme = false) {
                if (homeVisible) {
                    holder.SaveableStateProvider("pickup-home") {
                        HomeScreen(
                            state = HomeUiState(
                                loaded = true,
                                groups = groups,
                                empty = HomeEmpty.NONE,
                                monthlyPicked = 0,
                                lastSyncAt = null,
                                unrecognizedCount = 0,
                                showWidgetHint = false,
                                smsPermissionGranted = false,
                                notificationAccessGranted = false,
                            ),
                            listState = listState,
                            now = now,
                            headerMinimized = false,
                            sampleGroups = emptyList(),
                            onOpenPoint = { _, _ -> homeVisible = false },
                            onOpenDemo = {},
                            showBackgroundNote = false,
                            onDismissBackgroundNote = {},
                            onOpenSettings = {},
                            onOpenUnrecognized = {},
                            onManualImport = {},
                            onDismissWidgetHint = {},
                            onPinWidget = {},
                            onOpenAccounts = {},
                            onOpenNotificationSettings = {},
                            onRefresh = {},
                            onManagePoint = null,
                            onSuspectYes = {},
                            onSuspectNo = {},
                            mergeUndoName = null,
                            onUndoMerge = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithContentDescription("搜索").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("北门")
        compose.onNodeWithText("今天到").performClick()
        compose.runOnIdle { scroll() }
        compose.waitUntil { list.firstVisibleItemIndex == 8 && list.firstVisibleItemScrollOffset == 17 }
        compose.runOnIdle { homeVisible = false }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { homeVisible = true }

        compose.onNodeWithText("北门", substring = false).assertExists()
        compose.onNodeWithText("今天到").assertIsSelected()
        compose.runOnIdle {
            assertEquals(8, list.firstVisibleItemIndex)
            assertEquals(17, list.firstVisibleItemScrollOffset)
        }
    }
}
