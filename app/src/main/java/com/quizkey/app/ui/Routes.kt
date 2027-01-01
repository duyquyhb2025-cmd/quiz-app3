package com.quizkey.app.ui

object Routes {
    const val HOME = "home"
    const val SCAN = "scan"
    const val RESULTS = "results"
    const val LIBRARY = "library"
    const val SETTINGS = "settings"
    const val DATA = "data"
    const val QUIZ_DETAILS = "quiz_details/{quizId}"

    fun quizDetails(quizId: Long): String = "quiz_details/$quizId"
}
