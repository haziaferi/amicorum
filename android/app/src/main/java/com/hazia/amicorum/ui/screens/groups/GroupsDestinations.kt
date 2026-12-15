package com.hazia.amicorum.ui.screens.groups

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.toRoute
import com.hazia.amicorum.AppContainer
import com.hazia.amicorum.ui.FriendRoute
import com.hazia.amicorum.ui.GroupDetailRoute
import com.hazia.amicorum.ui.GroupsRoute

// The two destinations as AppNavHost calls them. Back follows the stack, which is BACK_TO
// (www/js/main.js:318) by construction: groups is only entered from home, and group-detail
// only from groups.

private const val TOAST_KEY = "groups.toast"

@Composable
fun GroupsDestination(navController: NavHostController, entry: NavBackStackEntry) {
    val records = AppContainer.from(LocalContext.current).records
    val message by entry.savedStateHandle.getStateFlow<String?>(TOAST_KEY, null).collectAsStateWithLifecycle()
    GroupsScreen(
        records = records,
        // Only while on top: a second tap during the exit would pop home and leave nothing.
        onBack = { if (navController.currentBackStackEntry?.id == entry.id) navController.popBackStack() },
        onOpenGroup = { id -> navController.navigate(GroupDetailRoute(id)) },
        message = message,
        onMessageShown = { entry.savedStateHandle[TOAST_KEY] = null },
    )
}

@Composable
fun GroupDetailDestination(navController: NavHostController, entry: NavBackStackEntry) {
    val records = AppContainer.from(LocalContext.current).records
    val id = entry.toRoute<GroupDetailRoute>().id
    // Pop only while this entry is on top, so a back press already under way is not doubled.
    val back = { if (navController.currentBackStackEntry?.id == entry.id) navController.popBackStack(); Unit }
    GroupDetailScreen(
        records = records,
        groupId = id,
        onBack = back,
        onOpenFriend = { friendId -> navController.navigate(FriendRoute(friendId)) },
        onDeleted = { name ->
            runCatching { navController.getBackStackEntry<GroupsRoute>() }.getOrNull()
                ?.savedStateHandle?.set(TOAST_KEY, "Deleted $name")
            back()
        },
    )
}
