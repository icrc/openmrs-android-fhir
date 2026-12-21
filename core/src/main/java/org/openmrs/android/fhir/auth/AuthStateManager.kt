/*
* BSD 3-Clause License
*
* Redistribution and use in source and binary forms, with or without
* modification, are permitted provided that the following conditions are met:
*
* 1. Redistributions of source code must retain the above copyright notice, this
*    list of conditions and the following disclaimer.
*
* 2. Redistributions in binary form must reproduce the above copyright notice,
*    this list of conditions and the following disclaimer in the documentation
*    and/or other materials provided with the distribution.
*
* 3. Neither the name of the copyright holder nor the names of its
*    contributors may be used to endorse or promote products derived from
*    this software without specific prior written permission.
*
* THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
* AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
* IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
* DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
* FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
* DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
* SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
* CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
* OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
* OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
*/
package org.openmrs.android.fhir.auth

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.EndSessionRequest
import net.openid.appauth.TokenResponse
import org.openmrs.android.fhir.FhirApplication
import org.openmrs.android.fhir.auth.model.BasicAuthState
import org.openmrs.android.fhir.extensions.decodeToByteArray
import org.openmrs.android.fhir.extensions.encodeToString
import org.openmrs.android.fhir.extensions.fromJson
import org.openmrs.android.fhir.extensions.hoursInMillis
import org.openmrs.android.fhir.extensions.minutesInMillis
import org.openmrs.android.fhir.extensions.toJson
import timber.log.Timber

/**
 * An example persistence mechanism for an [AuthState] instance. This stores the instance in a
 * shared preferences file, and provides thread-safe access and mutation.
 */
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "AUTH_STATE")

class AuthStateManager private constructor(private val context: Context) {

  private val key by lazy { stringPreferencesKey("STATE") }
  private val basicAuthStateKey by lazy { stringPreferencesKey("BASIC_AUTH_STATE") }
  private val usernameIV by lazy { stringPreferencesKey("USERNAME_IV") }
  private val passwordIV by lazy { stringPreferencesKey("PASSWORD_IV") }
  private val failedAttemptsKey by lazy { intPreferencesKey("FAILED_ATTEMPTS") }
  private val lockOutDurationKey by lazy { longPreferencesKey("LOCK_OUT_DURATION") }

  val current: AuthState
    get() {
      val serializedJson = runBlocking { context.dataStore.data.first()[key] } ?: return AuthState()
      return AuthState.jsonDeserialize(serializedJson)
    }

  suspend fun replace(state: AuthState) {
    context.dataStore.edit { pref -> pref[key] = state.jsonSerializeString() }
  }

  suspend fun updateAfterAuthorization(
    response: AuthorizationResponse?,
    ex: AuthorizationException?,
  ) {
    val current = current
    current.update(response, ex)
    replace(current)
  }

  suspend fun updateAfterTokenResponse(
    response: TokenResponse?,
    ex: AuthorizationException?,
  ) {
    val current = current
    current.update(response, ex)
    replace(current)
  }

  fun endSessionRequest(pendingIntentSuccess: PendingIntent, pendingIntentCancel: PendingIntent) {
    val authConfig = AuthConfiguration.getInstance(context)
    current.authorizationServiceConfiguration?.let {
      val endSessionRequest =
        EndSessionRequest.Builder(it)
          .setIdTokenHint(current.idToken)
          .setPostLogoutRedirectUri(authConfig.redirectUri)
          .build()
      val authService = AuthorizationService(context)
      authService.performEndSessionRequest(
        endSessionRequest,
        pendingIntentSuccess,
        pendingIntentCancel,
      )
    }
  }

  /** The sign-in methods the login page offers, as configured by `auth_method`. */
  fun getOfferedAuthMethods(): Set<AuthMethod> =
    AuthMethod.offeredBy(FhirApplication.authMethod(context))

  /**
   * The method the current session was signed in with. With a single configured method that is the
   * method; when the login page offers both, it is the one the user last signed in with.
   */
  fun getAuthMethod(): AuthMethod {
    val offered = getOfferedAuthMethods()
    if (offered.size == 1) return offered.first()
    val stored =
      activeMethodPrefs.getString(ACTIVE_METHOD_KEY, null)?.let {
        runCatching { AuthMethod.fromValue(it) }.getOrNull()
      }
    return stored?.takeIf { it in offered }
      ?: if (AuthMethod.OPENID in offered && current.isAuthorized) {
        AuthMethod.OPENID
      } else {
        AuthMethod.BASIC
      }
  }

  fun setActiveAuthMethod(method: AuthMethod) {
    activeMethodPrefs.edit().putString(ACTIVE_METHOD_KEY, method.value).apply()
  }

  private val activeMethodPrefs
    get() = context.getSharedPreferences(ACTIVE_METHOD_PREFS, Context.MODE_PRIVATE)

  suspend fun isAuthenticated(): Boolean {
    val authMethod = getAuthMethod()
    return when (authMethod) {
      AuthMethod.BASIC -> {
        val basicAuthState = getBasicAuthState()
        val isAuthenticated =
          basicAuthState.authenticated && basicAuthState.expiryEpoch > System.currentTimeMillis()
        if (isAuthenticated) return true
        resetBasicAuthCredentials()
        return false
      }
      AuthMethod.OPENID -> {
        // Only a token that is still valid counts here: asking AppAuth for one that has run out
        // would try to refresh it. Opening the app offline is decided by hasSavedSession(), and
        // the token is renewed by LoginRepository.renewAccessTokenIfNeeded().
        current.isAuthorized && !current.needsTokenRefresh
      }
    }
  }

  /**
   * Whether a session saved on this device can be used as it is, so that opening the app again does
   * not ask for the credentials: a username and password login that has not run out, or a single
   * sign-on session whose access token is valid or can be renewed with its refresh token. Changes
   * nothing; the server's word on it comes from the session validator.
   */
  suspend fun hasSavedSession(): Boolean =
    try {
      when (getAuthMethod()) {
        AuthMethod.BASIC ->
          getBasicAuthState().let {
            it.authenticated && it.expiryEpoch > System.currentTimeMillis()
          }
        AuthMethod.OPENID ->
          current.isAuthorized &&
            (!current.needsTokenRefresh || !current.refreshToken.isNullOrEmpty())
      }
    } catch (e: Exception) {
      // E.g. the key that protects the stored credentials is gone.
      false
    }

  suspend fun updateBasicAuthCredentials(username: String, password: String) {
    val key = KeystoreHelper.getKey()
    val (encryptedUsername, uIV) = EncryptionHelper.encrypt(username, key)
    val (encryptedPassword, pIV) = EncryptionHelper.encrypt(password, key)
    val basicAuthState =
      BasicAuthState(
        username = encryptedUsername,
        password = encryptedPassword,
        authenticated = true,
        expiryEpoch = System.currentTimeMillis() + BASIC_AUTH_EXPIRY_HOURS.hoursInMillis,
      )
    context.dataStore.edit { pref -> pref[basicAuthStateKey] = basicAuthState.toJson() }
    context.dataStore.edit { pref -> pref[usernameIV] = uIV.encodeToString() }
    context.dataStore.edit { pref -> pref[passwordIV] = pIV.encodeToString() }
  }

  suspend fun resetBasicAuthCredentials() {
    val basicAuthState = BasicAuthState()
    context.dataStore.edit { pref -> pref[basicAuthStateKey] = basicAuthState.toJson() }
  }

  suspend fun getBasicAuthState(): BasicAuthState {
    val basicAuthStateString = context.dataStore.data.first()[basicAuthStateKey]
    val usernameIV = context.dataStore.data.first()[usernameIV] ?: ""
    val passwordIV = context.dataStore.data.first()[passwordIV] ?: ""
    if (usernameIV.isEmpty() || passwordIV.isEmpty()) {
      return BasicAuthState()
    }
    val basicAuthState = basicAuthStateString?.fromJson<BasicAuthState>() ?: return BasicAuthState()
    return try {
      val key = KeystoreHelper.getKey()
      BasicAuthState(
        username =
          EncryptionHelper.decrypt(
            basicAuthState.username,
            key,
            usernameIV.decodeToByteArray(),
          ),
        password =
          EncryptionHelper.decrypt(
            basicAuthState.password,
            key,
            passwordIV.decodeToByteArray(),
          ),
        expiryEpoch = basicAuthState.expiryEpoch,
        authenticated = basicAuthState.authenticated,
      )
    } catch (e: Exception) {
      Timber.e(e, "The saved credentials cannot be read, the user has to sign in again")
      BasicAuthState()
    }
  }

  suspend fun incrementFailedAttempts() {
    val newFailedAttemptValue = getFailedAttemptValue() + 1
    updateFailedAttemptValue(newFailedAttemptValue)
    if (newFailedAttemptValue >= MAX_FAILED_ATTEMPTS) {
      val lockoutEndTime = System.currentTimeMillis() + MAX_LOCKOUT_DURATION_MINS.minutesInMillis
      updateLockedOutDuration(lockoutEndTime)
      updateFailedAttemptValue(0)
    }
  }

  suspend fun isLockedOut(): Boolean {
    val lockedOutDuration = getLockOutDurationValue()
    if (lockedOutDuration > System.currentTimeMillis()) return true
    updateLockedOutDuration(System.currentTimeMillis())
    return false
  }

  private suspend fun getFailedAttemptValue(): Int {
    return context.dataStore.data.first()[failedAttemptsKey] ?: 0
  }

  private suspend fun getLockOutDurationValue(): Long {
    return context.dataStore.data.first()[lockOutDurationKey] ?: System.currentTimeMillis()
  }

  private suspend fun updateLockedOutDuration(value: Long) {
    context.dataStore.edit { pref -> pref[lockOutDurationKey] = value }
  }

  private suspend fun updateFailedAttemptValue(value: Int) {
    context.dataStore.edit { pref -> pref[failedAttemptsKey] = value }
  }

  suspend fun clearAuthDataStore() {
    context.dataStore.edit { it.clear() }
    activeMethodPrefs.edit().remove(ACTIVE_METHOD_KEY).apply()
  }

  companion object {
    @SuppressLint("StaticFieldLeak") private var INSTANCE: AuthStateManager? = null

    private const val ACTIVE_METHOD_PREFS = "auth_active_method"
    private const val ACTIVE_METHOD_KEY = "method"
    private const val MAX_FAILED_ATTEMPTS = 5
    private const val MAX_LOCKOUT_DURATION_MINS = 5
    private const val BASIC_AUTH_EXPIRY_HOURS = 24

    @Synchronized
    fun getInstance(context: Context): AuthStateManager {
      if (INSTANCE == null) {
        INSTANCE = AuthStateManager(context.applicationContext)
      }
      return INSTANCE as AuthStateManager
    }
  }
}
