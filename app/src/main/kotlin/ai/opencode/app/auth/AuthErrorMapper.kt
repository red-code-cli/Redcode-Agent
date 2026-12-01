package ai.opencode.app.auth

import ai.opencode.core.auth.AuthRecentLoginRequiredException
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuthActionCodeException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException

/** Maps Firebase/CredentialManager exceptions to friendly English messages (never raw errors). */
object AuthErrorMapper {
    data class MappedError(
        val message: String,
        val isSilentCancel: Boolean = false,
        val isExpiredLink: Boolean = false,
    )

    fun mapGoogle(error: Throwable): MappedError {
        if (error is GetCredentialCancellationException) {
            return MappedError(message = "", isSilentCancel = true)
        }
        return MappedError(message = "Google sign-in failed. Please try again.")
    }

    fun map(error: Throwable): MappedError = when (error) {
        is GetCredentialCancellationException -> MappedError(message = "", isSilentCancel = true)
        is FirebaseNetworkException -> MappedError("Check your internet connection.")
        is FirebaseTooManyRequestsException -> MappedError("Too many attempts. Try again later.")
        is FirebaseAuthUserCollisionException -> MappedError("This email is already registered.")
        is FirebaseAuthWeakPasswordException -> MappedError("Password must be at least 8 characters.")
        is FirebaseAuthInvalidUserException -> MappedError("No account found with this email.")
        is FirebaseAuthActionCodeException -> MappedError("This link has expired.", isExpiredLink = true)
        is FirebaseAuthRecentLoginRequiredException,
        is AuthRecentLoginRequiredException,
        -> MappedError("Please log in again before completing this action.")
        is FirebaseAuthInvalidCredentialsException -> {
            val code = error.errorCode
            when (code) {
                "ERROR_INVALID_EMAIL" -> MappedError("Enter a valid email address.")
                "ERROR_EXPIRED_ACTION_CODE", "ERROR_INVALID_ACTION_CODE" ->
                    MappedError("This link has expired.", isExpiredLink = true)
                else -> MappedError("Incorrect email or password.")
            }
        }
        is FirebaseAuthException -> when (error.errorCode) {
            "ERROR_EMAIL_ALREADY_IN_USE" -> MappedError("This email is already registered.")
            "ERROR_INVALID_EMAIL" -> MappedError("Enter a valid email address.")
            "ERROR_WEAK_PASSWORD" -> MappedError("Password must be at least 8 characters.")
            "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" ->
                MappedError("Incorrect email or password.")
            "ERROR_USER_NOT_FOUND" -> MappedError("No account found with this email.")
            "ERROR_NETWORK_REQUEST_FAILED" -> MappedError("Check your internet connection.")
            "ERROR_TOO_MANY_REQUESTS" -> MappedError("Too many attempts. Try again later.")
            "ERROR_USER_DISABLED" -> MappedError("This account has been disabled.")
            "ERROR_REQUIRES_RECENT_LOGIN" -> MappedError("Please log in again before completing this action.")
            "ERROR_EXPIRED_ACTION_CODE", "ERROR_INVALID_ACTION_CODE" ->
                MappedError("This link has expired.", isExpiredLink = true)
            else -> MappedError("Something went wrong. Please try again.")
        }
        else -> MappedError("Something went wrong. Please try again.")
    }

    internal const val MISSING_WEB_CLIENT_ID = "missing_web_client_id"
}
