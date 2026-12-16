package com.ismartcoding.plain.ui.web

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.ismartcoding.plain.appContext
import com.ismartcoding.plain.i18n.*
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.platform.system.RootHelper
import com.ismartcoding.plain.services.screenmirror.RootScreenMirrorControl
import com.ismartcoding.plain.ui.base.*
import com.ismartcoding.plain.ui.components.DialogHelper
import com.ismartcoding.plain.ui.components.PSwitch
import com.ismartcoding.plain.ui.navigation.Routing
import com.ismartcoding.plain.ui.theme.PlainTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreenControlSettingsPage(navController: NavHostController) {
    val shizukuStep = rememberShizukuStep()
    val accessibilityEnabled = rememberAccessibilityControlEnabled()
    val rootEnabled by RootScreenMirrorControl.enabled.collectAsState()
    val rootGranted by RootHelper.granted.collectAsState()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }

    fun performAction(action: suspend () -> Unit) {
        if (pending) return
        pending = true
        scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showScreenControlRootError(error)
            } finally {
                pending = false
            }
        }
    }

    val showRoot = rootEnabled || RootHelper.su != null
    val actionModifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
    PScaffold(topBar = {
        PTopAppBar(
            title = stringResource(Res.string.screen_control_title),
            onNavigateBack = { navController.navigateUp() },
        )
    }) { padding ->
        val margin = Modifier.padding(horizontal = PlainTheme.PAGE_HORIZONTAL_MARGIN)
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
            if (showRoot) {
                PSectionTitle(stringResource(Res.string.screen_control_root_title))
                PCard(modifier = margin) {
                    if (rootEnabled || rootGranted) {
                        PListItem(
                            title = stringResource(Res.string.screen_control_root_switch_description),
                            subtitle = stringResource(Res.string.screen_control_root_hint),
                            action = {
                                PSwitch(
                                    checked = rootEnabled,
                                    enabled = !pending,
                                    onCheckedChange = { enabled ->
                                        performAction { RootScreenMirrorControl.setEnabled(enabled) }
                                    },
                                )
                            },
                        )
                    } else {
                        PListItem(title = stringResource(Res.string.screen_control_root_hint))
                        PFilledButton(
                            text = stringResource(Res.string.check_root_access),
                            modifier = actionModifier,
                            enabled = !pending,
                            onClick = {
                                performAction {
                                    if (!RootHelper.checkRoot()) {
                                        DialogHelper.showMessage(Res.string.root_access_not_granted)
                                    }
                                }
                            },
                        )
                    }
                }
                VerticalSpace(16.dp)
                PSectionTitle(stringResource(Res.string.screen_control_other_methods_section))
            }
            PCard(modifier = margin) {
                PListItem(
                    modifier = Modifier.clickable { navController.navigate(Routing.ShizukuSetup) },
                    title = stringResource(Res.string.wireless_debugging),
                    subtitle = stringResource(Res.string.screen_control_shizuku_hint),
                    value = stringResource(
                        if (shizukuStep == ShizukuStep.Ready) Res.string.access_status_enabled
                        else Res.string.access_status_disabled
                    ),
                    showMore = true,
                )
                PListItem(
                    modifier = Modifier.clickable { openAccessibilitySettings() },
                    title = stringResource(Res.string.screen_control_accessibility_title),
                    subtitle = stringResource(Res.string.screen_control_accessibility_hint),
                    value = stringResource(
                        if (accessibilityEnabled) Res.string.access_status_enabled
                        else Res.string.access_status_disabled
                    ),
                    showMore = true,
                )
            }
        }
    }
}

private fun openAccessibilitySettings() {
    try {
        appContext.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (error: Exception) {
        DialogHelper.showMessage(error)
    }
}

private fun showScreenControlRootError(error: Throwable) {
    LogCat.e("Could not update Root screen control: ${error.message ?: error}")
    DialogHelper.showMessage(Res.string.screen_control_root_update_failed)
}
