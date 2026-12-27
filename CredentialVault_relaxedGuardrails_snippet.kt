// Drop-in CredentialVault.kt additions for v0.9.22
// Add inside class CredentialVault:
var relaxedGuardrails: Boolean
    get() = prefs.getBoolean("relaxed_guardrails", false)
    set(value) = prefs.edit().putBoolean("relaxed_guardrails", value).apply()
