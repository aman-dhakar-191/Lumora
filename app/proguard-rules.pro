# Keep rules for libraries that require reflection can be added here.

# Credential Manager finds its Google Play services provider by reflection (MemoryBook sign-in).
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }
