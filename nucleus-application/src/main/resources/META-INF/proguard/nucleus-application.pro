# Optional integrations nucleus-application compiles against with compileOnly: an
# application that does not ship them never calls the entry points that use them.

# FileKit is initialized only when it is on the runtime classpath (the LinkageError
# of an absent one is caught), and withFileKitDialogSettings needs it to be called.
-dontwarn io.github.vinceglb.filekit.**

# NucleusWindow.share, authenticate and requestLocationAuthorization need the
# nucleus.share, nucleus.authentication and nucleus.location modules respectively.
-dontwarn dev.nucleusframework.share.**
-dontwarn dev.nucleusframework.authentication.**
-dontwarn dev.nucleusframework.location.**
