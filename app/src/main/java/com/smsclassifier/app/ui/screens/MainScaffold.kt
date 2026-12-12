package com.smsclassifier.app.ui.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import com.smsclassifier.app.AppContainer

private data class TopLevelDestination(
    val route: String,
    val label: String,
    val icon: ImageVector
)

private val TopLevelDestinations = listOf(
    TopLevelDestination("inbox", "Messages", Icons.Default.Inbox),
    TopLevelDestination("upcoming", "Upcoming", Icons.Default.Event),
    TopLevelDestination("flagged", "Protection", Icons.Default.Warning),
    TopLevelDestination("settings", "Settings", Icons.Default.Settings)
)

@Composable
fun MainBottomBar(
    navController: NavHostController,
    onInboxReselected: () -> Unit = {}
) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBar = TopLevelDestinations.any { it.route == currentRoute }
    if (!showBar) return

    NavigationBar {
        TopLevelDestinations.forEach { dest ->
            NavigationBarItem(
                selected = currentRoute == dest.route,
                onClick = {
                    if (currentRoute == dest.route) {
                        if (dest.route == "inbox") {
                            AppContainer.telemetry.logCtaTap("bottom_nav", "inbox_reset")
                            onInboxReselected()
                        }
                        return@NavigationBarItem
                    }
                    AppContainer.telemetry.logCtaTap("bottom_nav", dest.route)
                    navController.navigate(dest.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            // Saving the OTP destination while returning to the
                            // start destination can immediately restore OTP again.
                            saveState = dest.route != "inbox"
                        }
                        launchSingleTop = true
                        restoreState = dest.route != "inbox"
                    }
                },
                icon = { Icon(dest.icon, contentDescription = dest.label) },
                label = { Text(dest.label, style = MaterialTheme.typography.labelLarge) }
            )
        }
    }
}
