#pragma once

#include <gst/gst.h>

/* Pairs of seconds. NULL means the source did not supply timeline ranges. */
static inline GArray *buffered_ranges_from_query(GstQuery *query, gint64 durationMs) {
    GstFormat format;
    gint64 start, stop;
    gst_query_parse_buffering_range(query, &format, &start, &stop, NULL);
    const guint count = gst_query_get_n_buffering_ranges(query);
    // A source can report 100% fill with neither bounds nor individual ranges.
    if (count > G_MAXINT32 / 2 || (!count && (start < 0 || stop < start))) return NULL;

    double scale;
    if (format == GST_FORMAT_TIME) scale = 1.0 / GST_SECOND;
    else if (format == GST_FORMAT_PERCENT && durationMs > 0) scale = durationMs / (1000.0 * GST_FORMAT_PERCENT_MAX);
    else return NULL;

    GArray *pairs = g_array_sized_new(FALSE, FALSE, sizeof(double), 2 * count);
    // Without individual ranges, the aggregate bounds can describe a single span.
    for (guint i = 0; i < MAX(count, 1u); ++i) {
        if (count && !gst_query_parse_nth_buffering_range(query, i, &start, &stop)) continue;
        if (start < 0 || stop <= start) continue;
        const double pair[] = {start * scale, stop * scale};
        g_array_append_vals(pairs, pair, 2);
    }
    return pairs;
}
