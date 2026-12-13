package com.alchemistaloha.xflow.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alchemistaloha.xflow.core.account.AccountLogic
import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.data.client.AccountStore
import com.alchemistaloha.xflow.data.subscriptions.FollowingSync
import com.alchemistaloha.xflow.ui.auth.LoginScreen
import com.alchemistaloha.xflow.ui.nav.Navigator
import com.alchemistaloha.xflow.ui.theme.AppColors
import com.alchemistaloha.xflow.ui.theme.AppIconButton
import com.alchemistaloha.xflow.ui.theme.listSubtitleStyle
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Signed-in accounts: which one is active, switching, adding and removing.
 * Each account keeps its own following list, synced from X automatically.
 */
@Composable
fun AccountsScreen() {
    val accounts by AccountStore.accounts.collectAsStateWithLifecycle()
    val active by AccountStore.state.collectAsStateWithLifecycle()
    val sync by FollowingSync.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<Account?>(null) }

    SettingsPage("Accounts") {
        if (accounts.isEmpty()) {
            ListRow(
                title = "Not logged in",
                subtitle = "Sign in to load your For You timeline and following list.",
            )
        }
        for (account in accounts) {
            val isActive = active?.let { AccountLogic.isSameAccount(it, account) } == true
            ListRow(
                title = "@${account.screenName}",
                subtitle = if (isActive) "Active account" else "Tap to switch",
                onTap = if (isActive) null else {
                    { scope.launch { AccountStore.switchTo(account) } }
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isActive) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = "Active account",
                                tint = AppColors.accent,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        AppIconButton(
                            icon = Icons.Filled.DeleteOutline,
                            onTap = { removing = account },
                            tooltip = "Remove @${account.screenName}",
                            tint = AppColors.danger,
                        )
                    }
                },
                leading = null,
                modifier = Modifier,
            )
        }
        SettingsDivider()
        ListRow(
            leading = Icons.Filled.Add,
            title = "Add account",
            subtitle = "Sign in with another X account",
            onTap = { Navigator.push { LoginScreen() } },
        )
        if (active != null) {
            ListRow(
                leading = Icons.Filled.Sync,
                title = "Sync following from account",
                subtitle = when {
                    sync.syncing -> "Syncing…"
                    sync.error != null -> sync.error
                    sync.message != null -> sync.message
                    sync.lastSyncedAtMillis != null ->
                        "Last synced ${DateFormat.getDateTimeInstance().format(Date(sync.lastSyncedAtMillis!!))}"
                    else -> "Subscriptions update automatically from who you follow"
                },
                onTap = if (sync.syncing) null else {
                    { FollowingSync.syncNow() }
                },
                trailing = if (sync.syncing) {
                    { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                } else {
                    null
                },
            )
        }
        Text(
            "Each account keeps its own subscriptions. Adding an account clears the " +
                "WebView sign-in first; switching restores that account's saved cookies " +
                "for in-app pages. A page already open keeps its session until it reloads.",
            style = listSubtitleStyle,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }

    removing?.let { account ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove @${account.screenName}?") },
            text = {
                Text(
                    "Its saved session and subscription list are removed from this device. " +
                        "Other accounts are not affected.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removing = null
                        scope.launch { AccountStore.remove(account) }
                    },
                ) { Text("Remove", color = AppColors.danger, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text("Cancel") }
            },
        )
    }
}

/** Round initial-letter avatar for the active account, for top bars. */
@Composable
fun AccountAvatar(account: Account, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(AppColors.accent, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            account.screenName.removePrefix("@").take(1).uppercase().ifEmpty { "?" },
            color = Color.White,
            fontWeight = FontWeight.Bold,
        )
    }
}
