package com.example.sistema_tienda.data.local

import android.app.Activity
import android.content.MutableContextWrapper
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.example.sistema_tienda.BuildConfig
import com.example.sistema_tienda.erp.GoogleAccessException
import com.example.sistema_tienda.erp.GoogleSignIn
import kotlinx.coroutines.CancellationException
import java.util.UUID

class AndroidGoogleSignIn(private val activity: Activity) : GoogleSignIn {
    override suspend fun idToken(): String {
        val clientId = BuildConfig.GOOGLE_CLIENT_ID
        if (clientId.isBlank()) throw GoogleAccessException("El acceso con Google aún no está habilitado en esta aplicación. Solicita su activación al administrador.")
        try {
            val option = GetSignInWithGoogleOption.Builder(clientId).setNonce(UUID.randomUUID().toString()).build()
            val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
            val credential = CredentialManager.create(activity).getCredential(MutableContextWrapper(activity), request).credential
            if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
                throw GoogleAccessException("No se pudo verificar la cuenta de Google. Selecciónala nuevamente.")
            return GoogleIdTokenCredential.createFrom(credential.data).idToken
        } catch (e: CancellationException) { throw e }
        catch (e: GetCredentialCancellationException) { throw GoogleAccessException("Acceso con Google cancelado.") }
        catch (e: GetCredentialException) { throw GoogleAccessException("No se pudo abrir Google. Comprueba tu conexión y que tienes una cuenta de Google en el dispositivo.") }
    }
}
