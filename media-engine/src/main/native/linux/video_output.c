/*
 * Linux video output: the GPU path from a GStreamer pipeline to window-runtime's TextureView.
 *
 * One hub per process: a GBM device on the first usable render node, an EGL display on it and a
 * root desktop-GL context (surfaceless). It is handed to every pipeline as its GL display and
 * application context, so the GL context GStreamer creates (glupload, glcolorconvert, NVDEC's GL
 * output) shares textures with ours: a decoded frame (VA-API / V4L2 DMA-BUF imported by glupload,
 * NVDEC's GL memory, or a software decoder's frame uploaded by glupload) is converted to RGBA by
 * GStreamer on the GPU and read here as a texture, never copied through the CPU.
 *
 * One output per session: an EGL context of its own in the hub's share group, and one RGBA
 * DMA-BUF (a GBM buffer) bound as the colour attachment of an FBO. Each frame is one draw from
 * GStreamer's texture into that FBO, with the track's rotation applied (as the macOS engine does
 * with Metal), then glFinish: TextureView samples the buffer itself, so the frame is whole before
 * the JVM is told about it.
 *
 * GBM is dlopen-ed (it is only an allocator here); EGL and GL come with libgstgl (GL entry points
 * through each context's GstGLFuncs table).
 */
#include "video_output.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <gst/gl/egl/gstgldisplay_egl.h>
#include <gst/gl/gstglfuncs.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifndef EGL_PLATFORM_GBM_KHR
#define EGL_PLATFORM_GBM_KHR 0x31D7
#endif
#ifndef EGL_LINUX_DMA_BUF_EXT
#define EGL_LINUX_DMA_BUF_EXT 0x3270
#define EGL_LINUX_DRM_FOURCC_EXT 0x3271
#define EGL_DMA_BUF_PLANE0_FD_EXT 0x3272
#define EGL_DMA_BUF_PLANE0_OFFSET_EXT 0x3273
#define EGL_DMA_BUF_PLANE0_PITCH_EXT 0x3274
#endif
#ifndef EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT
#define EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT 0x3443
#define EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT 0x3444
#endif

/* DRM_FORMAT_ABGR8888: R, G, B, A in memory, what a GL RGBA render target is. */
#define FOURCC_ABGR8888 0x34324241
#define GBM_BO_USE_RENDERING (1 << 2)
#define MODIFIER_INVALID 0x00FFFFFFFFFFFFFFULL

typedef void *(*PFN_gbm_create_device)(int);
typedef void *(*PFN_gbm_bo_create)(void *, uint32_t, uint32_t, uint32_t, uint32_t);
typedef void (*PFN_gbm_bo_destroy)(void *);
typedef int (*PFN_gbm_bo_get_fd)(void *);
typedef uint32_t (*PFN_gbm_bo_get_stride)(void *);
typedef uint64_t (*PFN_gbm_bo_get_modifier)(void *);
typedef uint32_t (*PFN_gbm_bo_get_offset)(void *, int);

static PFN_gbm_create_device p_gbm_create_device;
static PFN_gbm_bo_create p_gbm_bo_create;
static PFN_gbm_bo_destroy p_gbm_bo_destroy;
static PFN_gbm_bo_get_fd p_gbm_bo_get_fd;
static PFN_gbm_bo_get_stride p_gbm_bo_get_stride;
static PFN_gbm_bo_get_modifier p_gbm_bo_get_modifier;
static PFN_gbm_bo_get_offset p_gbm_bo_get_offset;
static PFNEGLCREATEIMAGEKHRPROC p_eglCreateImageKHR;
static PFNEGLDESTROYIMAGEKHRPROC p_eglDestroyImageKHR;

/* The hub. Written once by hub_init (g_once), read-only afterwards. */
static void *g_gbm;
static EGLDisplay g_display = EGL_NO_DISPLAY;
static EGLConfig g_config;
static EGLContext g_root = EGL_NO_CONTEXT;
static GstGLAPI g_api;
static int g_core; /* 1: 3.3 core profile, 0: 3.0 compatibility */
static GstGLDisplay *g_gstDisplay;
static GstGLContext *g_gstRoot;
static const char *g_reason = "not initialised";

const char *vo_unavailable_reason(void) { return g_reason; }

typedef struct {
    EGLDisplay display;
    EGLContext context;
    EGLSurface draw, read;
    EGLenum api;
} Binding;

static Binding save_binding(void) {
    Binding b = {eglGetCurrentDisplay(), eglGetCurrentContext(), eglGetCurrentSurface(EGL_DRAW),
                 eglGetCurrentSurface(EGL_READ), eglQueryAPI()};
    return b;
}

/* Puts back whatever the thread had current: a session drawing from a thread that renders
 * something else (a test driving both sides) must not leave it without its context. */
static void restore_binding(const Binding *b) {
    // The context current with the API it was made current under, then that API bound again.
    if (b->context != EGL_NO_CONTEXT && b->display != EGL_NO_DISPLAY) {
        eglBindAPI(b->api);
        eglMakeCurrent(b->display, b->draw, b->read, b->context);
    } else {
        eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    eglBindAPI(b->api);
}

static int resolve_gbm(void) {
    void *lib = dlopen("libgbm.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (!lib) lib = dlopen("libgbm.so", RTLD_LAZY | RTLD_LOCAL);
    if (!lib) return 0;
    p_gbm_create_device = (PFN_gbm_create_device)dlsym(lib, "gbm_create_device");
    p_gbm_bo_create = (PFN_gbm_bo_create)dlsym(lib, "gbm_bo_create");
    p_gbm_bo_destroy = (PFN_gbm_bo_destroy)dlsym(lib, "gbm_bo_destroy");
    p_gbm_bo_get_fd = (PFN_gbm_bo_get_fd)dlsym(lib, "gbm_bo_get_fd");
    p_gbm_bo_get_stride = (PFN_gbm_bo_get_stride)dlsym(lib, "gbm_bo_get_stride");
    p_gbm_bo_get_modifier = (PFN_gbm_bo_get_modifier)dlsym(lib, "gbm_bo_get_modifier");
    p_gbm_bo_get_offset = (PFN_gbm_bo_get_offset)dlsym(lib, "gbm_bo_get_offset");
    return p_gbm_create_device && p_gbm_bo_create && p_gbm_bo_destroy && p_gbm_bo_get_fd && p_gbm_bo_get_stride;
}

static EGLContext create_context(EGLContext share) {
    // The bound client API is per thread (OpenGL ES by default): bound here, on the thread that
    // creates, or the desktop GL config does not match.
    eglBindAPI(EGL_OPENGL_API);
    if (g_core) {
        const EGLint core[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 3,
                               EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT, EGL_NONE};
        return eglCreateContext(g_display, g_config, share, core);
    }
    const EGLint compat[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 0,
                             EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT,
                             EGL_NONE};
    return eglCreateContext(g_display, g_config, share, compat);
}

/* Wraps [context] for GStreamer: current on this thread while its GL functions are resolved. */
static GstGLContext *wrap_context(EGLContext context) {
    Binding saved = save_binding();
    eglBindAPI(EGL_OPENGL_API);
    if (!eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, context)) {
        restore_binding(&saved);
        return NULL;
    }
    GstGLContext *wrapped = gst_gl_context_new_wrapped(g_gstDisplay, (guintptr)context, GST_GL_PLATFORM_EGL, g_api);
    GError *error = NULL;
    if (wrapped) {
        gst_gl_context_activate(wrapped, TRUE);
        if (!gst_gl_context_fill_info(wrapped, &error)) {
            g_clear_error(&error);
            gst_gl_context_activate(wrapped, FALSE);
            gst_object_unref(wrapped);
            wrapped = NULL;
        } else {
            gst_gl_context_activate(wrapped, FALSE);
        }
    }
    restore_binding(&saved);
    return wrapped;
}

static int has_extension(const char *list, const char *name) {
    if (!list) return 0;
    const size_t n = strlen(name);
    for (const char *p = list; (p = strstr(p, name)) != NULL; p += n) {
        if ((p == list || p[-1] == ' ') && (p[n] == ' ' || p[n] == '\0')) return 1;
    }
    return 0;
}

static gpointer hub_init(gpointer unused) {
    (void)unused;
    if (!resolve_gbm()) {
        g_reason = "libgbm not found";
        return NULL;
    }
    for (int minor = 128; minor < 136 && !g_gbm; minor++) {
        char path[32];
        snprintf(path, sizeof path, "/dev/dri/renderD%d", minor);
        const int fd = open(path, O_RDWR | O_CLOEXEC);
        if (fd < 0) continue;
        g_gbm = p_gbm_create_device(fd);
        if (!g_gbm) close(fd);
    }
    if (!g_gbm) {
        g_reason = "no usable /dev/dri/renderD* node";
        return NULL;
    }
    PFNEGLGETPLATFORMDISPLAYEXTPROC getPlatformDisplay =
        (PFNEGLGETPLATFORMDISPLAYEXTPROC)eglGetProcAddress("eglGetPlatformDisplayEXT");
    p_eglCreateImageKHR = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    p_eglDestroyImageKHR = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    if (!getPlatformDisplay || !p_eglCreateImageKHR || !p_eglDestroyImageKHR) {
        g_reason = "EGL without platform displays or images";
        return NULL;
    }
    g_display = getPlatformDisplay(EGL_PLATFORM_GBM_KHR, g_gbm, NULL);
    EGLint major = 0, minor = 0;
    if (g_display == EGL_NO_DISPLAY || !eglInitialize(g_display, &major, &minor)) {
        g_display = EGL_NO_DISPLAY;
        g_reason = "no EGL display on the render node";
        return NULL;
    }
    const char *extensions = eglQueryString(g_display, EGL_EXTENSIONS);
    if (!has_extension(extensions, "EGL_EXT_image_dma_buf_import") ||
        !has_extension(extensions, "EGL_KHR_surfaceless_context")) {
        g_reason = "EGL without DMA-BUF import or surfaceless contexts";
        return NULL;
    }
    eglBindAPI(EGL_OPENGL_API);
    const EGLint configAttrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
                                  EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
    EGLint count = 0;
    if (!eglChooseConfig(g_display, configAttrs, &g_config, 1, &count) || count < 1) {
        g_reason = "no desktop GL config";
        return NULL;
    }
    // Desktop GL: NVDEC hands GL memory only to a desktop GL context (with GLES it falls back to
    // system memory, a CPU copy). Core 3.3 where the driver has it, 3.0 compatibility otherwise.
    g_core = 1;
    g_root = create_context(EGL_NO_CONTEXT);
    if (g_root == EGL_NO_CONTEXT) {
        g_core = 0;
        g_root = create_context(EGL_NO_CONTEXT);
    }
    if (g_root == EGL_NO_CONTEXT) {
        g_reason = "cannot create a desktop GL context";
        return NULL;
    }
    g_api = g_core ? GST_GL_API_OPENGL3 : GST_GL_API_OPENGL;
    g_gstDisplay = GST_GL_DISPLAY(gst_gl_display_egl_new_with_egl_display(g_display));
    // GStreamer's own contexts must be of our API, or they cannot share with ours.
    gst_gl_display_filter_gl_api(g_gstDisplay, g_api);
    g_gstRoot = wrap_context(g_root);
    if (!g_gstRoot) {
        gst_object_unref(g_gstDisplay);
        g_gstDisplay = NULL;
        g_reason = "GStreamer cannot use the GL context";
        return NULL;
    }
    g_reason = NULL;
    return GINT_TO_POINTER(1);
}

static int hub_ready(void) {
    static GOnce once = G_ONCE_INIT;
    return g_once(&once, hub_init, NULL) != NULL;
}

GstGLDisplay *vo_gst_display(void) { return hub_ready() ? g_gstDisplay : NULL; }

GstGLContext *vo_gst_app_context(void) { return hub_ready() ? g_gstRoot : NULL; }

/* One allocation of the session's picture. */
typedef struct {
    void *bo;
    EGLImageKHR image;
    GLuint texture;
    GLuint fbo;
    VoTexture tex;
} Target;

struct VideoOutput {
    EGLContext context;
    GstGLContext *gst; /* our context wrapped: its GL table, and sync waits */
    GLuint program, vao, upload;
    GLint matrixLocation;
    int uploadWidth, uploadHeight;
    Target current, previous;
};

static const char *kVertex330 =
    "#version 330 core\n"
    "out vec2 uv;\n"
    "void main() {\n"
    "  vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1)) * 2.0 - 1.0;\n"
    "  uv = p * 0.5 + 0.5;\n"
    "  gl_Position = vec4(p, 0.0, 1.0);\n"
    "}\n";
static const char *kFragment330 =
    "#version 330 core\n"
    "in vec2 uv;\n"
    "out vec4 color;\n"
    "uniform sampler2D frame;\n"
    "uniform mat2 m;\n"
    "void main() { color = vec4(texture(frame, m * (uv - 0.5) + 0.5).rgb, 1.0); }\n";
static const char *kVertex130 =
    "#version 130\n"
    "out vec2 uv;\n"
    "void main() {\n"
    "  vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1)) * 2.0 - 1.0;\n"
    "  uv = p * 0.5 + 0.5;\n"
    "  gl_Position = vec4(p, 0.0, 1.0);\n"
    "}\n";
static const char *kFragment130 =
    "#version 130\n"
    "in vec2 uv;\n"
    "uniform sampler2D frame;\n"
    "uniform mat2 m;\n"
    "void main() { gl_FragColor = vec4(texture(frame, m * (uv - 0.5) + 0.5).rgb, 1.0); }\n";

static GLuint compile(const GstGLFuncs *gl, GLenum type, const char *source) {
    GLuint shader = gl->CreateShader(type);
    gl->ShaderSource(shader, 1, &source, NULL);
    gl->CompileShader(shader);
    GLint ok = 0;
    gl->GetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {0};
        gl->GetShaderInfoLog(shader, sizeof log - 1, NULL, log);
        fprintf(stderr, "nucleus_mediaplayer: shader: %s\n", log);
        gl->DeleteShader(shader);
        return 0;
    }
    return shader;
}

/* Binds the output's context on the calling thread (GStreamer's streaming thread). */
static int bind(VideoOutput *vo, Binding *saved) {
    *saved = save_binding();
    eglBindAPI(EGL_OPENGL_API);
    if (!eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, vo->context)) return 0;
    gst_gl_context_activate(vo->gst, TRUE);
    return 1;
}

static void unbind(VideoOutput *vo, const Binding *saved) {
    gst_gl_context_activate(vo->gst, FALSE);
    restore_binding(saved);
}

/*
 * Buffers given up, kept a few seconds before their descriptor is closed. TextureView keys its
 * imports by the source, the descriptor number among them: closed at once, the number comes back
 * for the next buffer of the same size, and a composition still holding the old import would show
 * the dead buffer as the new one.
 */
typedef struct {
    void *bo;
    int fd;
    gint64 at;
} Retired;

#define RETIRE_US (3 * G_USEC_PER_SEC)

static GMutex g_retiredLock;
static GArray *g_retired; /* Retired */

/* Frees the buffers retired long enough ago (all of them with [all]). */
static void reap_retired(gboolean all) {
    const gint64 now = g_get_monotonic_time();
    g_mutex_lock(&g_retiredLock);
    if (g_retired) {
        for (guint i = 0; i < g_retired->len;) {
            Retired *r = &g_array_index(g_retired, Retired, i);
            if (all || now - r->at >= RETIRE_US) {
                if (r->fd >= 0) close(r->fd);
                if (r->bo) p_gbm_bo_destroy(r->bo);
                g_array_remove_index_fast(g_retired, i);
            } else {
                i++;
            }
        }
    }
    g_mutex_unlock(&g_retiredLock);
}

static void retire(void *bo, int fd) {
    if (!bo && fd < 0) return;
    Retired r = {bo, fd, g_get_monotonic_time()};
    g_mutex_lock(&g_retiredLock);
    if (!g_retired) g_retired = g_array_new(FALSE, FALSE, sizeof(Retired));
    g_array_append_val(g_retired, r);
    g_mutex_unlock(&g_retiredLock);
}

static void free_target(VideoOutput *vo, Target *t) {
    const GstGLFuncs *gl = vo->gst->gl_vtable;
    if (t->fbo) gl->DeleteFramebuffers(1, &t->fbo);
    if (t->texture) gl->DeleteTextures(1, &t->texture);
    if (t->image != EGL_NO_IMAGE_KHR && t->image) p_eglDestroyImageKHR(g_display, t->image);
    retire(t->bo, t->bo ? t->tex.fd : -1);
    memset(t, 0, sizeof(*t));
    t->tex.fd = -1;
}

/*
 * Runs [work] on a thread of its own and waits for it. Session contexts are created and destroyed
 * there, never on the caller's thread: an open can come from a thread that has the window's own
 * EGL context current (a playlist preparing its next item from the UI thread), and switching that
 * thread to a context of another display failed there now and then, leaving the session without
 * a picture.
 */
static gpointer on_clean_thread(GThreadFunc work, gpointer data) {
    GThread *thread = g_thread_new("nucleus-media-gl", work, data);
    return g_thread_join(thread);
}

static gpointer create_now(gpointer unused);
static gpointer destroy_now(gpointer vo);

VideoOutput *vo_create(void) { return on_clean_thread(create_now, NULL); }

static gpointer create_now(gpointer unused) {
    (void)unused;
    if (!hub_ready()) return NULL;
    reap_retired(FALSE);
    VideoOutput *vo = calloc(1, sizeof(VideoOutput));
    vo->current.tex.fd = vo->previous.tex.fd = -1;
    vo->context = create_context(g_root);
    if (vo->context == EGL_NO_CONTEXT) {
        free(vo);
        return NULL;
    }
    vo->gst = wrap_context(vo->context);
    if (!vo->gst) {
        eglDestroyContext(g_display, vo->context);
        free(vo);
        return NULL;
    }
    Binding saved;
    if (!bind(vo, &saved)) {
        vo_destroy(vo);
        return NULL;
    }
    const GstGLFuncs *gl = vo->gst->gl_vtable;
    GLuint vs = compile(gl, GL_VERTEX_SHADER, g_core ? kVertex330 : kVertex130);
    GLuint fs = compile(gl, GL_FRAGMENT_SHADER, g_core ? kFragment330 : kFragment130);
    if (vs && fs) {
        vo->program = gl->CreateProgram();
        gl->AttachShader(vo->program, vs);
        gl->AttachShader(vo->program, fs);
        gl->LinkProgram(vo->program);
        GLint ok = 0;
        gl->GetProgramiv(vo->program, GL_LINK_STATUS, &ok);
        if (!ok) {
            gl->DeleteProgram(vo->program);
            vo->program = 0;
        }
    }
    if (vs) gl->DeleteShader(vs);
    if (fs) gl->DeleteShader(fs);
    if (vo->program) {
        gl->UseProgram(vo->program);
        gl->Uniform1i(gl->GetUniformLocation(vo->program, "frame"), 0);
        vo->matrixLocation = gl->GetUniformLocation(vo->program, "m");
        gl->UseProgram(0);
    }
    if (gl->GenVertexArrays) gl->GenVertexArrays(1, &vo->vao);
    unbind(vo, &saved);
    if (!vo->program) {
        vo_destroy(vo);
        return NULL;
    }
    return vo;
}

void vo_destroy(VideoOutput *vo) {
    if (vo) on_clean_thread(destroy_now, vo);
}

static gpointer destroy_now(gpointer data) {
    VideoOutput *vo = data;
    reap_retired(FALSE);
    Binding saved;
    if (vo->gst && bind(vo, &saved)) {
        const GstGLFuncs *gl = vo->gst->gl_vtable;
        free_target(vo, &vo->current);
        free_target(vo, &vo->previous);
        if (vo->upload) gl->DeleteTextures(1, &vo->upload);
        if (vo->program) gl->DeleteProgram(vo->program);
        if (vo->vao && gl->DeleteVertexArrays) gl->DeleteVertexArrays(1, &vo->vao);
        gl->Finish();
        unbind(vo, &saved);
    }
    if (vo->gst) gst_object_unref(vo->gst);
    if (vo->context != EGL_NO_CONTEXT) eglDestroyContext(g_display, vo->context);
    free(vo);
    return NULL;
}

/* Allocates a [w] x [h] picture: a GBM buffer, imported back as the colour attachment of an FBO. */
static int allocate(VideoOutput *vo, Target *t, int w, int h) {
    const GstGLFuncs *gl = vo->gst->gl_vtable;
    memset(t, 0, sizeof(*t));
    t->tex.fd = -1;
    t->bo = p_gbm_bo_create(g_gbm, (uint32_t)w, (uint32_t)h, FOURCC_ABGR8888, GBM_BO_USE_RENDERING);
    if (!t->bo) return 0;
    t->tex.fd = p_gbm_bo_get_fd(t->bo);
    t->tex.width = w;
    t->tex.height = h;
    t->tex.stride = (int)p_gbm_bo_get_stride(t->bo);
    t->tex.offset = p_gbm_bo_get_offset ? (int)p_gbm_bo_get_offset(t->bo, 0) : 0;
    t->tex.modifier = p_gbm_bo_get_modifier ? p_gbm_bo_get_modifier(t->bo) : MODIFIER_INVALID;
    t->tex.fourcc = FOURCC_ABGR8888;
    if (t->tex.fd < 0) return 0;
    EGLint attrs[32];
    int n = 0;
    attrs[n++] = EGL_WIDTH;
    attrs[n++] = w;
    attrs[n++] = EGL_HEIGHT;
    attrs[n++] = h;
    attrs[n++] = EGL_LINUX_DRM_FOURCC_EXT;
    attrs[n++] = FOURCC_ABGR8888;
    attrs[n++] = EGL_DMA_BUF_PLANE0_FD_EXT;
    attrs[n++] = t->tex.fd;
    attrs[n++] = EGL_DMA_BUF_PLANE0_OFFSET_EXT;
    attrs[n++] = t->tex.offset;
    attrs[n++] = EGL_DMA_BUF_PLANE0_PITCH_EXT;
    attrs[n++] = t->tex.stride;
    if (t->tex.modifier != MODIFIER_INVALID) {
        attrs[n++] = EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT;
        attrs[n++] = (EGLint)(t->tex.modifier & 0xFFFFFFFFu);
        attrs[n++] = EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT;
        attrs[n++] = (EGLint)(t->tex.modifier >> 32);
    }
    attrs[n++] = EGL_NONE;
    t->image = p_eglCreateImageKHR(g_display, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, NULL, attrs);
    if (t->image == EGL_NO_IMAGE_KHR) {
        fprintf(stderr, "nucleus_mediaplayer: %dx%d DMA-BUF import failed (0x%x)\n", w, h, eglGetError());
        return 0;
    }
    gl->GenTextures(1, &t->texture);
    gl->BindTexture(GL_TEXTURE_2D, t->texture);
    gl->EGLImageTargetTexture2D(GL_TEXTURE_2D, t->image);
    gl->BindTexture(GL_TEXTURE_2D, 0);
    gl->GenFramebuffers(1, &t->fbo);
    gl->BindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    gl->FramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->texture, 0);
    const GLenum status = gl->CheckFramebufferStatus(GL_FRAMEBUFFER);
    gl->BindFramebuffer(GL_FRAMEBUFFER, 0);
    if (status != GL_FRAMEBUFFER_COMPLETE) {
        fprintf(stderr, "nucleus_mediaplayer: %dx%d render target incomplete (0x%x)\n", w, h, status);
    }
    return status == GL_FRAMEBUFFER_COMPLETE;
}

/* Uploads a system-memory RGBA frame into the output's own texture (software path). */
static GLuint upload_frame(VideoOutput *vo, GstBuffer *buffer, const GstVideoInfo *info) {
    const GstGLFuncs *gl = vo->gst->gl_vtable;
    GstVideoFrame frame;
    if (!gst_video_frame_map(&frame, (GstVideoInfo *)info, buffer, GST_MAP_READ)) return 0;
    const int w = GST_VIDEO_FRAME_WIDTH(&frame), h = GST_VIDEO_FRAME_HEIGHT(&frame);
    if (!vo->upload) gl->GenTextures(1, &vo->upload);
    gl->BindTexture(GL_TEXTURE_2D, vo->upload);
    gl->PixelStorei(GL_UNPACK_ROW_LENGTH, GST_VIDEO_FRAME_PLANE_STRIDE(&frame, 0) / 4);
    gl->PixelStorei(GL_UNPACK_ALIGNMENT, 4);
    if (w != vo->uploadWidth || h != vo->uploadHeight) {
        gl->TexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE,
                       GST_VIDEO_FRAME_PLANE_DATA(&frame, 0));
        vo->uploadWidth = w;
        vo->uploadHeight = h;
    } else {
        gl->TexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE,
                          GST_VIDEO_FRAME_PLANE_DATA(&frame, 0));
    }
    gl->PixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    gst_video_frame_unmap(&frame);
    return vo->upload;
}

int vo_draw(VideoOutput *vo, GstBuffer *buffer, const GstVideoInfo *info, gboolean isGl, const float matrix[4],
            int displayWidth, int displayHeight, VoTexture *out) {
    if (!vo || displayWidth <= 0 || displayHeight <= 0) return 0;
    Binding saved;
    if (!bind(vo, &saved)) return 0;
    const GstGLFuncs *gl = vo->gst->gl_vtable;
    int result = 1;
    if (vo->current.tex.width != displayWidth || vo->current.tex.height != displayHeight || !vo->current.fbo) {
        free_target(vo, &vo->previous);
        vo->previous = vo->current;
        if (!allocate(vo, &vo->current, displayWidth, displayHeight)) {
            free_target(vo, &vo->current);
            unbind(vo, &saved);
            return 0;
        }
        result = 2;
        *out = vo->current.tex;
    }
    GLuint source = 0;
    if (isGl) {
        GstMemory *memory = gst_buffer_peek_memory(buffer, 0);
        if (gst_is_gl_memory(memory)) {
            GstGLSyncMeta *sync = gst_buffer_get_gl_sync_meta(buffer);
            // GStreamer's context wrote the texture: our context waits for those commands.
            if (sync) gst_gl_sync_meta_wait(sync, vo->gst);
            source = gst_gl_memory_get_texture_id((GstGLMemory *)memory);
        }
    } else {
        source = upload_frame(vo, buffer, info);
    }
    if (!source) {
        unbind(vo, &saved);
        return result == 2 ? 2 : 0;
    }
    gl->BindFramebuffer(GL_FRAMEBUFFER, vo->current.fbo);
    gl->Viewport(0, 0, displayWidth, displayHeight);
    gl->Disable(GL_BLEND);
    gl->Disable(GL_SCISSOR_TEST);
    gl->Disable(GL_DEPTH_TEST);
    gl->UseProgram(vo->program);
    gl->UniformMatrix2fv(vo->matrixLocation, 1, GL_FALSE, matrix);
    gl->ActiveTexture(GL_TEXTURE0);
    gl->BindTexture(GL_TEXTURE_2D, source);
    gl->TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    gl->TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    gl->TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    gl->TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    if (vo->vao) gl->BindVertexArray(vo->vao);
    gl->DrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (vo->vao) gl->BindVertexArray(0);
    gl->BindTexture(GL_TEXTURE_2D, 0);
    gl->UseProgram(0);
    gl->BindFramebuffer(GL_FRAMEBUFFER, 0);
    // TextureView samples this buffer as it is: the whole frame must be there first.
    gl->Finish();
    unbind(vo, &saved);
    return result;
}
