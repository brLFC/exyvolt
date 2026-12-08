# ExyVolt - R8 rules (shrinks and optimizes bytecode; library rules are merged automatically).
# Keep unobfuscated: the project is open-source, so logcat stack traces preserve real class and method names.
# Bytecode positions are translated back to source lines using mapping.txt from the same build via R8 Retrace.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
