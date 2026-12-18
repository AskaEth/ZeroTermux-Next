# The JCA creates these by the class names Ed25519Provider registers, so R8 must keep the
# classes and their no-argument constructors.
-keep class dev.zerotermux.ssh.data.Ed25519PublicKeyFactory { <init>(); }
-keep class dev.zerotermux.ssh.data.Ed25519VerifySignature { <init>(); }

# pty.c binds Java_dev_zerotermux_terminal_data_PtyProcess_<method>, so the class name and
# the native method names must survive obfuscation.
-keepclasseswithmembernames class dev.zerotermux.terminal.data.PtyProcess {
    native <methods>;
}

# ids.c FindClass'es dev.zerotermux.runtime.data.GuestGroup to build the array
# AndroidGroups.nativeGroups returns, so the class name and the (gid, name)
# constructor must survive obfuscation.
-keep class dev.zerotermux.runtime.data.GuestGroup {
    <init>(int, java.lang.String);
}

# sshlib's Ed25519Provider registers JCA services under names it builds at run time from
# java.`package`.name ("<package>.Ed25519KeyFactory" and friends), so the package and the
# classes it names must keep their names.
-keep class org.connectbot.sshlib.crypto.ed25519.** { *; }

# TermlibScrollback replaces the emulator's scrollback history by name (termlib has no setting for it).
-keep class org.connectbot.terminal.ScrollbackHistory { <init>(int); }
-keepclassmembers class org.connectbot.terminal.TerminalEmulatorImpl { org.connectbot.terminal.ScrollbackHistory scrollback; }
-keepnames class org.connectbot.terminal.TerminalEmulatorImpl

# libjni_cb_term.so binds Java_org_connectbot_terminal_TerminalNative_<method>, and the
# native side resolves TerminalCallbacks methods and property classes by name through JNI,
# so the termlib public surface must keep its names — the coverage the Maven AAR's consumer
# rules gave before termlib moved into upstream/ source builds.
-keep public class org.connectbot.terminal.** {
    public *;
}
-keepclasseswithmembernames class org.connectbot.terminal.TerminalNative {
    native <methods>;
}

# zstd-jni's native code reads and writes the stream classes' fields (srcPos, dstPos and the rest)
# by name through JNI. Renaming any of them aborts the process on the first compressed write, which
# is what exporting an environment does first, so the whole package keeps its names and members.
-keep class com.github.luben.zstd.** { *; }
