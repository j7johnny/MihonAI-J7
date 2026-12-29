# 原生程式碼（JNI）會依名稱尋找這些類別
-keep class ai.onnxruntime.** { *; }
-keep class com.geniex.sdk.** { *; }
-keepclasseswithmembers class mihonai.translation.llm.LlamaNative { native <methods>; }
