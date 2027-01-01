package com.quizkey.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.quizkey.app.ui.MainViewModel
import com.quizkey.app.ui.Routes
import com.quizkey.app.ui.screens.AiResultsScreen
import com.quizkey.app.ui.screens.AutoSelectSettingsScreen
import com.quizkey.app.ui.screens.DataManagementScreen
import com.quizkey.app.ui.screens.HomeDashboardScreen
import com.quizkey.app.ui.screens.QuizDetailsScreen
import com.quizkey.app.ui.screens.SavedLibraryScreen
import com.quizkey.app.ui.screens.ScanQuestionsScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            QuizKeyTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    QuizKeyNavRoot()
                }
            }
        }
    }
}

@Composable
private fun QuizKeyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}

@Composable
private fun QuizKeyNavRoot(vm: MainViewModel = viewModel()) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val statusMessage by vm.statusMessage.collectAsState()

    LaunchedEffect(statusMessage) {
        statusMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.clearStatus()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            composable(Routes.HOME) {
                HomeDashboardScreen(
                    vm = vm,
                    onNavigate = { route -> navController.navigate(route) }
                )
            }
            composable(Routes.SCAN) {
                ScanQuestionsScreen(
                    vm = vm,
                    onBack = { navController.popBackStack() },
                    onOpenResults = { navController.navigate(Routes.RESULTS) }
                )
            }
            composable(Routes.RESULTS) {
                AiResultsScreen(
                    vm = vm,
                    onBack = { navController.popBackStack() },
                    onSaved = { quizId ->
                        navController.navigate(Routes.quizDetails(quizId)) {
                            popUpTo(Routes.HOME)
                        }
                    }
                )
            }
            composable(Routes.LIBRARY) {
                SavedLibraryScreen(
                    vm = vm,
                    onBack = { navController.popBackStack() },
                    onOpenQuiz = { quizId -> navController.navigate(Routes.quizDetails(quizId)) }
                )
            }
            composable(
                route = Routes.QUIZ_DETAILS,
                arguments = listOf(navArgument("quizId") { type = NavType.LongType })
            ) { backStackEntry ->
                val quizId = backStackEntry.arguments?.getLong("quizId") ?: return@composable
                QuizDetailsScreen(
                    quizId = quizId,
                    vm = vm,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.SETTINGS) {
                AutoSelectSettingsScreen(
                    vm = vm,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.DATA) {
                DataManagementScreen(
                    vm = vm,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
