# Vectorはスコープ内の全プロセスへAPKのDEX全体を展開するため、
# 難読化・最適化は無効にしたまま未到達のライブラリコードのみを除去する。
-dontobfuscate
-dontoptimize
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions

# モジュール本体およびリフレクション対象クラスはすべて保持する。
-keep class net.ryuya_dev.installoptimization.** { *; }

# libxposed API / Vector 連携クラスを保持する。
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# DexKit JNI バインディングを保持する。
-keep class org.luckypray.dexkit.** { *; }
-dontwarn org.luckypray.dexkit.**
