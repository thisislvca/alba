# Alba v1 has no reflection-based app code beyond AndroidX rules supplied by its libraries.

# Diagnostics report an error by its class name (alba.error_type); keep Alba's exception names readable.
-keepnames class me.lvca.alba.** extends java.lang.Throwable
