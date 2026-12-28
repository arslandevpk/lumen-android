# Preserve the Vulkan JNI bridge name and all external native methods.
-keep class com.lumen.viz.ui.VulkanNative {
    native <methods>;
}
