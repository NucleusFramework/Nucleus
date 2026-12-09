/*
 * NucleusPdf over PDFium (bblanchon/pdfium-binaries). See nucleus_pdf.h for the contract.
 * Plain C so the same file builds into the desktop JNI library, the Android .so and the
 * iOS static library without any C++ runtime of its own.
 */
#include "nucleus_pdf.h"

#include <stdlib.h>
#include <string.h>

#include "fpdf_doc.h"
#include "fpdf_formfill.h"
#include "fpdf_text.h"
#include "fpdfview.h"

typedef struct {
    FPDF_DOCUMENT doc;
    /* Form-fill environment, so widget appearances (fields, signatures) render. May be 0. */
    FPDF_FORMHANDLE form;
    /* PDFium reads the bytes lazily for the document's whole life: we own this copy. */
    void* bytes;
} NucleusPdfDocument;

typedef struct {
    float box[4];
    int32_t destPage;
    int32_t isWeb;
    uint16_t* uri;
    int32_t uriLength;
} NucleusPdfLink;

typedef struct {
    NucleusPdfDocument* owner;
    FPDF_PAGE page;
    /* Loaded on the first text call, closed with the page. */
    FPDF_TEXTPAGE text;
    int32_t textRectCount; /* -1 until FPDFText_CountRects ran */
    int32_t formLoaded;
    NucleusPdfLink* links;
    int32_t linkCount; /* -1 until collected */
} NucleusPdfPage;

/* Read-only widget rendering needs no callback: PDFium accepts an all-null info struct. It
 * must outlive every form handle, and holds no per-document state, hence one static copy. */
static FPDF_FORMFILLINFO g_formInfo;
static int g_initialized = 0;

static void ensureInitialized(void) {
    if (g_initialized) return;
    FPDF_LIBRARY_CONFIG config;
    memset(&config, 0, sizeof(config));
    config.version = 2;
    FPDF_InitLibraryWithConfig(&config);
    memset(&g_formInfo, 0, sizeof(g_formInfo));
    g_formInfo.version = 2;
    g_initialized = 1;
}

static int32_t minInt(int32_t a, int32_t b) { return a < b ? a : b; }

/* Copies [length] UTF-16 units into [out] (capacity-bounded) and returns [length]. */
static int32_t copyUnits(const uint16_t* units, int32_t length, uint16_t* out, int32_t capacity) {
    if (length < 0) length = 0;
    if (out != NULL && capacity > 0 && length > 0) {
        memcpy(out, units, (size_t)minInt(length, capacity) * sizeof(uint16_t));
    }
    return length;
}

/*
 * The length of a PDFium UTF-16 result of [written] units that ends with its terminating NUL:
 * only that terminator is dropped. A NUL inside the text, or right before the terminator, is a
 * real character (a <00> glyph), and dropping it would shift every index after it.
 */
static int32_t withoutTerminator(const uint16_t* units, int32_t written) {
    if (written <= 0) return 0;
    return units[written - 1] == 0 ? written - 1 : written;
}

void* NucleusPdf_alloc(int32_t size) {
    if (size <= 0) return NULL;
    return calloc(1, (size_t)size);
}

void NucleusPdf_free(void* ptr) { free(ptr); }

void* NucleusPdf_openDocument(const void* data, int32_t size, const char* password, int32_t* outError) {
    ensureInitialized();
    if (outError) *outError = NUCLEUS_PDF_ERR_SUCCESS;
    if (data == NULL || size <= 0) {
        if (outError) *outError = NUCLEUS_PDF_ERR_FORMAT;
        return NULL;
    }
    NucleusPdfDocument* document = (NucleusPdfDocument*)calloc(1, sizeof(NucleusPdfDocument));
    void* bytes = malloc((size_t)size);
    if (document == NULL || bytes == NULL) {
        free(document);
        free(bytes);
        if (outError) *outError = NUCLEUS_PDF_ERR_OUT_OF_MEMORY;
        return NULL;
    }
    memcpy(bytes, data, (size_t)size);
    FPDF_DOCUMENT doc = FPDF_LoadMemDocument64(bytes, (size_t)size, password);
    if (doc == NULL) {
        if (outError) *outError = (int32_t)FPDF_GetLastError();
        free(bytes);
        free(document);
        return NULL;
    }
    document->doc = doc;
    document->bytes = bytes;
    document->form = FPDFDOC_InitFormFillEnvironment(doc, &g_formInfo);
    return document;
}

void NucleusPdf_closeDocument(void* handle) {
    NucleusPdfDocument* document = (NucleusPdfDocument*)handle;
    if (document == NULL) return;
    /* The form environment dereferences its document: it goes first. */
    if (document->form) FPDFDOC_ExitFormFillEnvironment(document->form);
    FPDF_CloseDocument(document->doc);
    free(document->bytes);
    free(document);
}

int32_t NucleusPdf_pageCount(void* handle) {
    NucleusPdfDocument* document = (NucleusPdfDocument*)handle;
    return document ? FPDF_GetPageCount(document->doc) : 0;
}

int32_t NucleusPdf_metaText(void* handle, const char* tag, uint16_t* out, int32_t capacity) {
    NucleusPdfDocument* document = (NucleusPdfDocument*)handle;
    if (document == NULL || tag == NULL) return 0;
    unsigned long bytes = FPDF_GetMetaText(document->doc, tag, NULL, 0);
    if (bytes <= 2) return 0;
    uint16_t* units = (uint16_t*)malloc(bytes);
    if (units == NULL) return 0;
    FPDF_GetMetaText(document->doc, tag, units, bytes);
    int32_t length = withoutTerminator(units, (int32_t)(bytes / 2));
    copyUnits(units, length, out, capacity);
    free(units);
    return length;
}

void* NucleusPdf_loadPage(void* handle, int32_t index) {
    NucleusPdfDocument* document = (NucleusPdfDocument*)handle;
    if (document == NULL) return NULL;
    FPDF_PAGE fpdfPage = FPDF_LoadPage(document->doc, index);
    if (fpdfPage == NULL) return NULL;
    NucleusPdfPage* page = (NucleusPdfPage*)calloc(1, sizeof(NucleusPdfPage));
    if (page == NULL) {
        FPDF_ClosePage(fpdfPage);
        return NULL;
    }
    page->owner = document;
    page->page = fpdfPage;
    page->textRectCount = -1;
    page->linkCount = -1;
    return page;
}

static void freeLinks(NucleusPdfPage* page) {
    for (int32_t i = 0; i < page->linkCount; i++) free(page->links[i].uri);
    free(page->links);
    page->links = NULL;
    page->linkCount = -1;
}

void NucleusPdf_closePage(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return;
    freeLinks(page);
    if (page->text) FPDFText_ClosePage(page->text);
    if (page->formLoaded) FORM_OnBeforeClosePage(page->page, page->owner->form);
    FPDF_ClosePage(page->page);
    free(page);
}

float NucleusPdf_pageWidth(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    return page ? FPDF_GetPageWidthF(page->page) : 0.0f;
}

float NucleusPdf_pageHeight(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    return page ? FPDF_GetPageHeightF(page->page) : 0.0f;
}

int32_t NucleusPdf_renderPage(
    void* handle, void* pixels, int32_t width, int32_t height, int32_t stride, int32_t flags) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL || pixels == NULL || width <= 0 || height <= 0 || stride < width * 4) return 0;
    FPDF_BITMAP bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, pixels, stride);
    if (bitmap == NULL) return 0;
    FPDFBitmap_FillRect(bitmap, 0, 0, width, height, 0xFFFFFFFF);
    int renderFlags = 0;
    if (flags & NUCLEUS_PDF_RENDER_ANNOTATIONS) renderFlags |= FPDF_ANNOT;
    if (flags & NUCLEUS_PDF_RENDER_RGBA) renderFlags |= FPDF_REVERSE_BYTE_ORDER;
    FPDF_RenderPageBitmap(bitmap, page->page, 0, 0, width, height, 0, renderFlags);
    FPDF_FORMHANDLE form = page->owner->form;
    if ((flags & NUCLEUS_PDF_RENDER_ANNOTATIONS) && form != NULL) {
        if (!page->formLoaded) {
            FORM_OnAfterLoadPage(page->page, form);
            page->formLoaded = 1;
        }
        FPDF_FFLDraw(form, bitmap, page->page, 0, 0, width, height, 0, renderFlags);
    }
    FPDFBitmap_Destroy(bitmap);
    return 1;
}

static FPDF_TEXTPAGE textPage(NucleusPdfPage* page) {
    if (page->text == NULL) page->text = FPDFText_LoadPage(page->page);
    return page->text;
}

int32_t NucleusPdf_charCount(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return 0;
    FPDF_TEXTPAGE text = textPage(page);
    if (text == NULL) return 0;
    int count = FPDFText_CountChars(text);
    return count > 0 ? count : 0;
}

int32_t NucleusPdf_pageText(void* handle, uint16_t* out, int32_t capacity) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return 0;
    FPDF_TEXTPAGE text = textPage(page);
    if (text == NULL) return 0;
    int32_t count = NucleusPdf_charCount(page);
    if (count <= 0) return 0;
    /*
     * FPDFText_GetText takes [count] characters, then encodes them to UTF-16: a character
     * outside the BMP takes two units, so the result can be up to 2 * count units plus the
     * terminator. A (count + 1)-unit buffer, what its documentation suggests, overflows.
     */
    uint16_t* units = (uint16_t*)malloc(((size_t)count * 2 + 1) * sizeof(uint16_t));
    if (units == NULL) return 0;
    /* Returns the units written, terminator included. */
    int written = FPDFText_GetText(text, 0, count, units);
    int32_t length = withoutTerminator(units, minInt(written, count * 2 + 1));
    copyUnits(units, length, out, capacity);
    free(units);
    return length;
}

int32_t NucleusPdf_charBoxes(void* handle, int32_t* codepoints, float* boxes, int32_t capacity) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL || codepoints == NULL || boxes == NULL) return 0;
    FPDF_TEXTPAGE text = textPage(page);
    if (text == NULL) return 0;
    int32_t count = minInt(NucleusPdf_charCount(page), capacity);
    for (int32_t i = 0; i < count; i++) {
        codepoints[i] = (int32_t)FPDFText_GetUnicode(text, i);
        double left = 0, right = 0, bottom = 0, top = 0;
        FPDFText_GetCharBox(text, i, &left, &right, &bottom, &top);
        boxes[i * 4 + 0] = (float)left;
        boxes[i * 4 + 1] = (float)bottom;
        boxes[i * 4 + 2] = (float)right;
        boxes[i * 4 + 3] = (float)top;
    }
    return count > 0 ? count : 0;
}

int32_t NucleusPdf_textRectCount(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return 0;
    if (page->textRectCount < 0) {
        FPDF_TEXTPAGE text = textPage(page);
        int count = text ? FPDFText_CountRects(text, 0, -1) : 0;
        page->textRectCount = count > 0 ? count : 0;
    }
    return page->textRectCount;
}

static int readTextRect(NucleusPdfPage* page, int32_t index, double* left, double* top, double* right, double* bottom) {
    if (index < 0 || index >= NucleusPdf_textRectCount(page)) return 0;
    return FPDFText_GetRect(page->text, index, left, top, right, bottom) ? 1 : 0;
}

int32_t NucleusPdf_textRect(void* handle, int32_t index, float* box) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL || box == NULL) return 0;
    double left = 0, top = 0, right = 0, bottom = 0;
    if (!readTextRect(page, index, &left, &top, &right, &bottom)) return 0;
    box[0] = (float)left;
    box[1] = (float)bottom;
    box[2] = (float)right;
    box[3] = (float)top;
    return 1;
}

int32_t NucleusPdf_textRectText(void* handle, int32_t index, uint16_t* out, int32_t capacity) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return 0;
    double left = 0, top = 0, right = 0, bottom = 0;
    if (!readTextRect(page, index, &left, &top, &right, &bottom)) return 0;
    int length = FPDFText_GetBoundedText(page->text, left, top, right, bottom, NULL, 0);
    if (length <= 0) return 0;
    uint16_t* units = (uint16_t*)malloc(((size_t)length + 1) * sizeof(uint16_t));
    if (units == NULL) return 0;
    /* Returns the units written, terminator excluded. */
    int written = FPDFText_GetBoundedText(page->text, left, top, right, bottom, units, length + 1);
    int32_t trimmed = written < 0 ? 0 : minInt(written, length);
    copyUnits(units, trimmed, out, capacity);
    free(units);
    return trimmed;
}

/* Appends a link, growing the page's array. Takes ownership of [uri]. Returns 0 on OOM. */
static int appendLink(NucleusPdfPage* page, int32_t* capacity, NucleusPdfLink link) {
    if (page->linkCount == *capacity) {
        int32_t grown = *capacity == 0 ? 8 : *capacity * 2;
        NucleusPdfLink* links = (NucleusPdfLink*)realloc(page->links, (size_t)grown * sizeof(NucleusPdfLink));
        if (links == NULL) {
            free(link.uri);
            return 0;
        }
        page->links = links;
        *capacity = grown;
    }
    page->links[page->linkCount++] = link;
    return 1;
}

static void collectAnnotationLinks(NucleusPdfPage* page, int32_t* capacity) {
    FPDF_DOCUMENT doc = page->owner->doc;
    int position = 0;
    FPDF_LINK annotation = NULL;
    while (FPDFLink_Enumerate(page->page, &position, &annotation)) {
        if (annotation == NULL) continue;
        FS_RECTF rect;
        if (!FPDFLink_GetAnnotRect(annotation, &rect)) continue;
        NucleusPdfLink link;
        memset(&link, 0, sizeof(link));
        link.box[0] = rect.left;
        link.box[1] = rect.bottom;
        link.box[2] = rect.right;
        link.box[3] = rect.top;
        link.destPage = -1;
        FPDF_ACTION action = FPDFLink_GetAction(annotation);
        unsigned long type = action ? FPDFAction_GetType(action) : PDFACTION_UNSUPPORTED;
        if (type == PDFACTION_URI) {
            /* A NUL-terminated 7-bit ASCII byte string, per the PDF specification. */
            unsigned long bytes = FPDFAction_GetURIPath(doc, action, NULL, 0);
            if (bytes > 1) {
                char* ascii = (char*)malloc(bytes);
                link.uri = (uint16_t*)malloc(bytes * sizeof(uint16_t));
                if (ascii != NULL && link.uri != NULL) {
                    FPDFAction_GetURIPath(doc, action, ascii, bytes);
                    int32_t length = 0;
                    while (length < (int32_t)bytes && ascii[length] != '\0') {
                        link.uri[length] = (uint16_t)(unsigned char)ascii[length];
                        length++;
                    }
                    link.uriLength = length;
                }
                free(ascii);
            }
        } else {
            FPDF_DEST dest = FPDFLink_GetDest(doc, annotation);
            if (dest == NULL && type == PDFACTION_GOTO) dest = FPDFAction_GetDest(doc, action);
            if (dest != NULL) link.destPage = FPDFDest_GetDestPageIndex(doc, dest);
            /* A damaged document can point past its last page (seen by the fuzzer). */
            if (link.destPage >= FPDF_GetPageCount(doc)) link.destPage = -1;
        }
        if (link.uriLength == 0 && link.destPage < 0) {
            free(link.uri);
            continue; /* nothing to act on */
        }
        if (!appendLink(page, capacity, link)) return;
    }
}

static void collectWebLinks(NucleusPdfPage* page, int32_t* capacity) {
    FPDF_TEXTPAGE text = textPage(page);
    if (text == NULL) return;
    FPDF_PAGELINK webLinks = FPDFLink_LoadWebLinks(text);
    if (webLinks == NULL) return;
    int count = FPDFLink_CountWebLinks(webLinks);
    for (int i = 0; i < count; i++) {
        int units = FPDFLink_GetURL(webLinks, i, NULL, 0);
        if (units <= 1) continue;
        uint16_t* url = (uint16_t*)malloc((size_t)units * sizeof(uint16_t));
        if (url == NULL) break;
        /* Returns the units written, terminator included. */
        int written = FPDFLink_GetURL(webLinks, i, url, units);
        int32_t length = withoutTerminator(url, minInt(written, units));
        /* A URL wrapping across lines has one rect per line, each clickable. */
        int rects = FPDFLink_CountRects(webLinks, i);
        for (int r = 0; r < rects && length > 0; r++) {
            double left = 0, top = 0, right = 0, bottom = 0;
            if (!FPDFLink_GetRect(webLinks, i, r, &left, &top, &right, &bottom)) continue;
            NucleusPdfLink link;
            memset(&link, 0, sizeof(link));
            link.box[0] = (float)left;
            link.box[1] = (float)bottom;
            link.box[2] = (float)right;
            link.box[3] = (float)top;
            link.destPage = -1;
            link.isWeb = 1;
            link.uri = (uint16_t*)malloc((size_t)length * sizeof(uint16_t));
            if (link.uri == NULL) break;
            memcpy(link.uri, url, (size_t)length * sizeof(uint16_t));
            link.uriLength = length;
            if (!appendLink(page, capacity, link)) break;
        }
        free(url);
    }
    FPDFLink_CloseWebLinks(webLinks);
}

int32_t NucleusPdf_linkCount(void* handle) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL) return 0;
    if (page->linkCount < 0) {
        int32_t capacity = 0;
        page->linkCount = 0;
        collectAnnotationLinks(page, &capacity);
        collectWebLinks(page, &capacity);
    }
    return page->linkCount;
}

int32_t NucleusPdf_link(void* handle, int32_t index, float* box, int32_t* destPage, int32_t* isWeb) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL || index < 0 || index >= NucleusPdf_linkCount(page)) return 0;
    const NucleusPdfLink* link = &page->links[index];
    if (box) memcpy(box, link->box, sizeof(link->box));
    if (destPage) *destPage = link->destPage;
    if (isWeb) *isWeb = link->isWeb;
    return 1;
}

int32_t NucleusPdf_linkUri(void* handle, int32_t index, uint16_t* out, int32_t capacity) {
    NucleusPdfPage* page = (NucleusPdfPage*)handle;
    if (page == NULL || index < 0 || index >= NucleusPdf_linkCount(page)) return 0;
    const NucleusPdfLink* link = &page->links[index];
    return copyUnits(link->uri, link->uriLength, out, capacity);
}
