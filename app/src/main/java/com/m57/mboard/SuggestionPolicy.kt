package com.m57.mboard

import android.text.InputType
import android.view.inputmethod.EditorInfo

/** Apps' NO_SUGGESTIONS flags never override the user's keyboard preferences. */
data class SuggestionPolicy(
    val numeric: Boolean,
    val reason: Reason,
    val allowComposing: Boolean = false,
    val maskedPassword: Boolean = false,
    val noPersonalizedLearning: Boolean = false,
) {
    val password get() = reason == Reason.PASSWORD

    enum class Reason { PASSWORD, ADDRESS, AVAILABLE }

    companion object {
        fun clearPasswordTransition(
            previousType: Int,
            nextType: Int,
        ): Boolean = previousType != nextType && (classify(previousType).password || classify(nextType).password)

        fun classify(
            inputType: Int,
            imeOptions: Int = 0,
        ): SuggestionPolicy {
            val inputClass = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val maskedPassword =
                (
                    inputClass == InputType.TYPE_CLASS_TEXT && variation in
                        setOf(
                            InputType.TYPE_TEXT_VARIATION_PASSWORD,
                            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                        )
                ) || (inputClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            val password =
                maskedPassword ||
                    (inputClass == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            val numeric = inputClass in setOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME)
            val reason =
                when {
                    password -> Reason.PASSWORD

                    inputClass == InputType.TYPE_CLASS_TEXT && variation in
                        setOf(
                            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                            InputType.TYPE_TEXT_VARIATION_URI,
                        )
                    -> Reason.ADDRESS

                    else -> Reason.AVAILABLE
                }
            val noSuggestions = (inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
            val noPersonalizedLearning = (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
            val allowComposing =
                inputClass == InputType.TYPE_CLASS_TEXT && !password && !numeric &&
                    reason == Reason.AVAILABLE && !noSuggestions
            return SuggestionPolicy(numeric, reason, allowComposing, maskedPassword, noPersonalizedLearning)
        }
    }
}
