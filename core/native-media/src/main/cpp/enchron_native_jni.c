#include "enchron_jni_common.h"

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#ifdef __ANDROID__
#include <dlfcn.h>
#include <pthread.h>
#include <android/hardware_buffer.h>
#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#endif

#include <ass/ass.h>
#include <ft2build.h>
#include FT_FREETYPE_H
#include <harfbuzz/hb.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libbluray/bluray.h>
#include <Limelight.h>
#include <openssl/crypto.h>
#include <opus/opus.h>
#include <smb2/smb2.h>
#include <smb2/libsmb2.h>

static JavaVM *g_enchron_jvm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_enchron_jvm = vm;
    return JNI_VERSION_1_6;
}

JavaVM *enchron_get_jvm(void) {
    return g_enchron_jvm;
}

JNIEnv *enchron_attach_env(int *did_attach) {
    if (did_attach) {
        *did_attach = 0;
    }
    if (!g_enchron_jvm) {
        return NULL;
    }
    JNIEnv *env = NULL;
    jint status = (*g_enchron_jvm)->GetEnv(g_enchron_jvm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_OK) {
        return env;
    }
    if (status == JNI_EDETACHED) {
        if ((*g_enchron_jvm)->AttachCurrentThread(g_enchron_jvm, &env, NULL) == JNI_OK) {
            if (did_attach) {
                *did_attach = 1;
            }
            return env;
        }
    }
    return NULL;
}

void enchron_detach_env(int did_attach) {
    if (did_attach && g_enchron_jvm) {
        (*g_enchron_jvm)->DetachCurrentThread(g_enchron_jvm);
    }
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMediaRuntime_nativeProbeVersions(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;

    const char *ff_ver = av_version_info();
    unsigned ff_fmt = avformat_version();
    unsigned ff_cod = avcodec_version();

    int ass_ver = ass_library_version();

    FT_Library ft_lib = NULL;
    FT_Int ft_major = 0, ft_minor = 0, ft_patch = 0;
    if (FT_Init_FreeType(&ft_lib) == 0 && ft_lib != NULL) {
        FT_Library_Version(ft_lib, &ft_major, &ft_minor, &ft_patch);
        FT_Done_FreeType(ft_lib);
    }

    const char *hb_ver = hb_version_string();

    int bd_major = 0, bd_minor = 0, bd_micro = 0;
    bd_get_version(&bd_major, &bd_minor, &bd_micro);

    struct smb2_context *smb = smb2_init_context();
    const char *smb_status = "failed";
    if (smb != NULL) {
        smb_status = "ready";
        smb2_destroy_context(smb);
    }

    const char *ssl_ver = OpenSSL_version(OPENSSL_VERSION);
    const char *opus_ver = opus_get_version_string();

    const char *ml_params = LiGetLaunchUrlQueryParameters();
    const char *ml_status = (ml_params != NULL && strlen(ml_params) > 0) ? "ready" : "failed";

    char out[2048];
    snprintf(
        out,
        sizeof(out),
        "ffmpeg=%s (avformat=%u.%u.%u, avcodec=%u.%u.%u)\n"
        "libass=0x%08x\n"
        "freetype=%d.%d.%d\n"
        "harfbuzz=%s\n"
        "libbluray=%d.%d.%d\n"
        "libsmb2=%s\n"
        "openssl=%s\n"
        "opus=%s\n"
        "moonlight=%s\n",
        ff_ver ? ff_ver : "unknown",
        (ff_fmt >> 16) & 0xff, (ff_fmt >> 8) & 0xff, ff_fmt & 0xff,
        (ff_cod >> 16) & 0xff, (ff_cod >> 8) & 0xff, ff_cod & 0xff,
        ass_ver,
        ft_major, ft_minor, ft_patch,
        hb_ver ? hb_ver : "unknown",
        bd_major, bd_minor, bd_micro,
        smb_status,
        ssl_ver ? ssl_ver : "unknown",
        opus_ver ? opus_ver : "unknown",
        ml_status
    );

    return (*env)->NewStringUTF(env, out);
}

#ifdef __ANDROID__
typedef int (*EnchronPfnAhbAllocate)(const AHardwareBuffer_Desc *desc, AHardwareBuffer **outBuffer);
typedef void (*EnchronPfnAhbRelease)(AHardwareBuffer *buffer);

static pthread_mutex_t g_vulkan_p010_probe_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_vulkan_p010_probe_cached = -1;

static int probe_vulkan_p010_import_android(void) {
    int supported = 0;
    void *android_lib = NULL;
    void *vk_lib = NULL;
    EnchronPfnAhbAllocate p_ahb_allocate = NULL;
    EnchronPfnAhbRelease p_ahb_release = NULL;
    PFN_vkCreateInstance p_vkCreateInstance = NULL;
    PFN_vkDestroyInstance p_vkDestroyInstance = NULL;
    PFN_vkEnumeratePhysicalDevices p_vkEnumeratePhysicalDevices = NULL;
    PFN_vkCreateDevice p_vkCreateDevice = NULL;
    PFN_vkDestroyDevice p_vkDestroyDevice = NULL;
    PFN_vkGetInstanceProcAddr p_vkGetInstanceProcAddr = NULL;
    PFN_vkGetDeviceProcAddr p_vkGetDeviceProcAddr = NULL;
    PFN_vkCreateImage p_vkCreateImage = NULL;
    PFN_vkDestroyImage p_vkDestroyImage = NULL;
    AHardwareBuffer *ahb = NULL;
    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkImage image = VK_NULL_HANDLE;

    android_lib = dlopen("libandroid.so", RTLD_LAZY);
    if (!android_lib) {
        goto cleanup;
    }
    vk_lib = dlopen("libvulkan.so", RTLD_LAZY);
    if (!vk_lib) {
        goto cleanup;
    }

    p_ahb_allocate = (EnchronPfnAhbAllocate)dlsym(android_lib, "AHardwareBuffer_allocate");
    p_ahb_release = (EnchronPfnAhbRelease)dlsym(android_lib, "AHardwareBuffer_release");
    p_vkCreateInstance = (PFN_vkCreateInstance)dlsym(vk_lib, "vkCreateInstance");
    p_vkDestroyInstance = (PFN_vkDestroyInstance)dlsym(vk_lib, "vkDestroyInstance");
    p_vkEnumeratePhysicalDevices = (PFN_vkEnumeratePhysicalDevices)dlsym(vk_lib, "vkEnumeratePhysicalDevices");
    p_vkCreateDevice = (PFN_vkCreateDevice)dlsym(vk_lib, "vkCreateDevice");
    p_vkDestroyDevice = (PFN_vkDestroyDevice)dlsym(vk_lib, "vkDestroyDevice");
    p_vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(vk_lib, "vkGetInstanceProcAddr");
    p_vkGetDeviceProcAddr = (PFN_vkGetDeviceProcAddr)dlsym(vk_lib, "vkGetDeviceProcAddr");
    p_vkCreateImage = (PFN_vkCreateImage)dlsym(vk_lib, "vkCreateImage");
    p_vkDestroyImage = (PFN_vkDestroyImage)dlsym(vk_lib, "vkDestroyImage");

    if (!p_ahb_allocate || !p_ahb_release ||
        !p_vkCreateInstance || !p_vkDestroyInstance ||
        !p_vkEnumeratePhysicalDevices || !p_vkCreateDevice || !p_vkDestroyDevice ||
        !p_vkGetInstanceProcAddr || !p_vkGetDeviceProcAddr ||
        !p_vkCreateImage || !p_vkDestroyImage) {
        goto cleanup;
    }

    AHardwareBuffer_Desc ahb_desc;
    memset(&ahb_desc, 0, sizeof(ahb_desc));
    ahb_desc.width = 64;
    ahb_desc.height = 64;
    ahb_desc.layers = 1;
    ahb_desc.format = AHARDWAREBUFFER_FORMAT_YCbCr_P010;
    ahb_desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (p_ahb_allocate(&ahb_desc, &ahb) != 0 || !ahb) {
        goto cleanup;
    }

    VkApplicationInfo app_info;
    memset(&app_info, 0, sizeof(app_info));
    app_info.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app_info.pApplicationName = "enchron_p010_probe";
    app_info.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo inst_info;
    memset(&inst_info, 0, sizeof(inst_info));
    inst_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    inst_info.pApplicationInfo = &app_info;
    if (p_vkCreateInstance(&inst_info, NULL, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        goto cleanup;
    }

    uint32_t phys_count = 0;
    if (p_vkEnumeratePhysicalDevices(instance, &phys_count, NULL) != VK_SUCCESS || phys_count == 0) {
        goto cleanup;
    }
    uint32_t one = 1;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkResult enum_res = p_vkEnumeratePhysicalDevices(instance, &one, &phys);
    if ((enum_res != VK_SUCCESS && enum_res != VK_INCOMPLETE) || phys == VK_NULL_HANDLE) {
        goto cleanup;
    }

    float queue_priority = 1.0f;
    VkDeviceQueueCreateInfo queue_info;
    memset(&queue_info, 0, sizeof(queue_info));
    queue_info.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queue_info.queueFamilyIndex = 0;
    queue_info.queueCount = 1;
    queue_info.pQueuePriorities = &queue_priority;

    const char *device_exts[2] = {
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
        VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME
    };
    VkDeviceCreateInfo dev_info;
    memset(&dev_info, 0, sizeof(dev_info));
    dev_info.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dev_info.queueCreateInfoCount = 1;
    dev_info.pQueueCreateInfos = &queue_info;
    dev_info.enabledExtensionCount = 2;
    dev_info.ppEnabledExtensionNames = device_exts;

    VkResult dev_res = p_vkCreateDevice(phys, &dev_info, NULL, &device);
    if (dev_res == VK_ERROR_EXTENSION_NOT_PRESENT) {
        dev_info.enabledExtensionCount = 1;
        dev_res = p_vkCreateDevice(phys, &dev_info, NULL, &device);
    }
    if (dev_res != VK_SUCCESS || device == VK_NULL_HANDLE) {
        goto cleanup;
    }

    PFN_vkGetAndroidHardwareBufferPropertiesANDROID p_vkGetAhbProps =
        (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)p_vkGetDeviceProcAddr(
            device,
            "vkGetAndroidHardwareBufferPropertiesANDROID"
        );
    if (!p_vkGetAhbProps) {
        p_vkGetAhbProps =
            (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)p_vkGetInstanceProcAddr(
                instance,
                "vkGetAndroidHardwareBufferPropertiesANDROID"
            );
    }
    if (!p_vkGetAhbProps) {
        goto cleanup;
    }

    PFN_vkCreateImage dev_create_image =
        (PFN_vkCreateImage)p_vkGetDeviceProcAddr(device, "vkCreateImage");
    if (dev_create_image) {
        p_vkCreateImage = dev_create_image;
    }
    PFN_vkDestroyImage dev_destroy_image =
        (PFN_vkDestroyImage)p_vkGetDeviceProcAddr(device, "vkDestroyImage");
    if (dev_destroy_image) {
        p_vkDestroyImage = dev_destroy_image;
    }

    VkAndroidHardwareBufferFormatPropertiesANDROID fmt_props;
    memset(&fmt_props, 0, sizeof(fmt_props));
    fmt_props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;

    VkAndroidHardwareBufferPropertiesANDROID ahb_props;
    memset(&ahb_props, 0, sizeof(ahb_props));
    ahb_props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    ahb_props.pNext = &fmt_props;

    if (p_vkGetAhbProps(device, ahb, &ahb_props) != VK_SUCCESS) {
        goto cleanup;
    }
    if (fmt_props.format == VK_FORMAT_UNDEFINED && fmt_props.externalFormat == 0) {
        goto cleanup;
    }

    VkExternalMemoryImageCreateInfo ext_mem_info;
    memset(&ext_mem_info, 0, sizeof(ext_mem_info));
    ext_mem_info.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    ext_mem_info.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

    VkExternalFormatANDROID ext_fmt;
    memset(&ext_fmt, 0, sizeof(ext_fmt));
    ext_fmt.sType = VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID;
    if (fmt_props.format == VK_FORMAT_UNDEFINED) {
        ext_fmt.externalFormat = fmt_props.externalFormat;
        ext_mem_info.pNext = &ext_fmt;
    }

    VkImageCreateInfo img_info;
    memset(&img_info, 0, sizeof(img_info));
    img_info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    img_info.pNext = &ext_mem_info;
    img_info.imageType = VK_IMAGE_TYPE_2D;
    img_info.format = fmt_props.format;
    img_info.extent.width = 64;
    img_info.extent.height = 64;
    img_info.extent.depth = 1;
    img_info.mipLevels = 1;
    img_info.arrayLayers = 1;
    img_info.samples = VK_SAMPLE_COUNT_1_BIT;
    img_info.tiling = VK_IMAGE_TILING_OPTIMAL;
    img_info.usage = VK_IMAGE_USAGE_SAMPLED_BIT;
    img_info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    img_info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    if (p_vkCreateImage(device, &img_info, NULL, &image) == VK_SUCCESS && image != VK_NULL_HANDLE) {
        supported = 1;
    }

cleanup:
    if (image != VK_NULL_HANDLE && device != VK_NULL_HANDLE && p_vkDestroyImage) {
        p_vkDestroyImage(device, image, NULL);
    }
    if (device != VK_NULL_HANDLE && p_vkDestroyDevice) {
        p_vkDestroyDevice(device, NULL);
    }
    if (instance != VK_NULL_HANDLE && p_vkDestroyInstance) {
        p_vkDestroyInstance(instance, NULL);
    }
    if (ahb != NULL && p_ahb_release) {
        p_ahb_release(ahb);
    }
    if (vk_lib != NULL) {
        dlclose(vk_lib);
    }
    if (android_lib != NULL) {
        dlclose(android_lib);
    }
    return supported;
}
#endif

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSupportsVulkanP010Import(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
#ifdef __ANDROID__
    pthread_mutex_lock(&g_vulkan_p010_probe_lock);
    if (g_vulkan_p010_probe_cached < 0) {
        g_vulkan_p010_probe_cached = probe_vulkan_p010_import_android();
    }
    int supported = g_vulkan_p010_probe_cached;
    pthread_mutex_unlock(&g_vulkan_p010_probe_lock);
    return supported ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_TRUE;
#endif
}
