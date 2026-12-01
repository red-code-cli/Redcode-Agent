package ai.opencode.app.auth

import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException

/** Maps Firebase/CredentialManager exceptions to friendly Hinglish messages (never raw errors). */
object AuthErrorMapper {
    data class MappedError(
        val message: String,
        val isSilentCancel: Boolean = false,
    )

    fun map(error: Throwable): MappedError = when (error) {
        is GetCredentialCancellationException -> MappedError(message = "", isSilentCancel = true)
        is NoCredentialException -> MappedError("Is device par koi Google account nahi mila. Email se continue karein.")
        is FirebaseNetworkException -> MappedError("Internet check karein")
        is FirebaseTooManyRequestsException -> MappedError("Bahut zyada attempts ho gaye. Thodi der baad try karein.")
        is FirebaseAuthUserCollisionException -> MappedError("Ye email pehle se registered hai")
        is FirebaseAuthWeakPasswordException -> MappedError("Password kam se kam 8 characters ka hona chahiye")
        is FirebaseAuthInvalidCredentialsException,
        is FirebaseAuthInvalidUserException,
        -> MappedError("Email ya password galat hai")
        is FirebaseAuthRecentLoginRequiredException -> MappedError("Suraksha ke liye pehle dubara login karein, phir account delete karein.")
        is FirebaseAuthException -> when (error.errorCode) {
            "ERROR_INVALID_EMAIL" -> MappedError("Sahi email address daalein")
            "ERROR_EMAIL_ALREADY_IN_USE" -> MappedError("Ye email pehle se registered hai")
            "ERROR_WRONG_PASSWORD", "ERROR_USER_NOT_FOUND", "ERROR_INVALID_CREDENTIAL" ->
                MappedError("Email ya password galat hai")
            "ERROR_NETWORK_REQUEST_FAILED" -> MappedError("Internet check karein")
            "ERROR_TOO_MANY_REQUESTS" -> MappedError("Bahut zyada attempts ho gaye. Thodi der baad try karein.")
            "ERROR_USER_DISABLED" -> MappedError("Ye account abhi active nahi hai. Support se sampark karein.")
            "ERROR_REQUIRES_RECENT_LOGIN" -> MappedError("Suraksha ke liye pehle dubara login karein, phir account delete karein.")
            else -> MappedError("Kuch galat ho gaya. Dobara try karein.")
        }
        is IllegalStateException -> {
            if (error.message == MISSING_WEB_CLIENT_ID) {
                MappedError("Google sign-in abhi configured nahi hai. Email se continue karein.")
            } else {
                MappedError("Kuch galat ho gaya. Dobara try karein.")
            }
        }
        else -> MappedError("Kuch galat ho gaya. Dobara try karein.")
    }

    internal const val MISSING_WEB_CLIENT_ID = "missing_web_client_id"
}
