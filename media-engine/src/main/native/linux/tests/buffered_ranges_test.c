#include "buffered_ranges.h"

static void time_ranges_preserve_gaps(void) {
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_PERCENT);
    gst_query_set_buffering_range(query, GST_FORMAT_TIME, 0, 7 * GST_SECOND, -1);
    g_assert_true(gst_query_add_buffering_range(query, 0, 2 * GST_SECOND));
    g_assert_true(gst_query_add_buffering_range(query, 5 * GST_SECOND, 7 * GST_SECOND));
    GArray *pairs = buffered_ranges_from_query(query, 0);
    const double expected[] = {0, 2, 5, 7};
    g_assert_nonnull(pairs);
    g_assert_cmpuint(pairs->len, ==, G_N_ELEMENTS(expected));
    for (guint i = 0; i < pairs->len; ++i) {
        g_assert_cmpfloat_with_epsilon(g_array_index(pairs, double, i), expected[i], 1e-9);
    }
    g_array_free(pairs, TRUE);
    gst_query_unref(query);
}

static void percent_bounds_need_a_duration(void) {
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_TIME);
    gst_query_set_buffering_range(query, GST_FORMAT_PERCENT, GST_FORMAT_PERCENT_MAX / 4, GST_FORMAT_PERCENT_MAX / 2, -1);
    g_assert_null(buffered_ranges_from_query(query, 0));
    GArray *pairs = buffered_ranges_from_query(query, 12000);
    g_assert_nonnull(pairs);
    g_assert_cmpuint(pairs->len, ==, 2);
    g_assert_cmpfloat_with_epsilon(g_array_index(pairs, double, 0), 3.0, 1e-9);
    g_assert_cmpfloat_with_epsilon(g_array_index(pairs, double, 1), 6.0, 1e-9);
    g_array_free(pairs, TRUE);
    gst_query_unref(query);
}

static void fill_level_and_byte_offsets_do_not_imply_time_ranges(void) {
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_TIME);
    gst_query_set_buffering_percent(query, FALSE, 100);
    g_assert_null(buffered_ranges_from_query(query, 10000));
    gst_query_set_buffering_range(query, GST_FORMAT_BYTES, 0, 1024, -1);
    g_assert_null(buffered_ranges_from_query(query, 10000));
    gst_query_set_buffering_range(query, GST_FORMAT_TIME, 0, 0, -1);
    GArray *empty = buffered_ranges_from_query(query, 10000);
    g_assert_nonnull(empty);
    g_assert_cmpuint(empty->len, ==, 0);
    g_array_free(empty, TRUE);
    gst_query_unref(query);
}

int main(int argc, char **argv) {
    gst_init(&argc, &argv);
    g_test_init(&argc, &argv, NULL);
    g_test_add_func("/buffered-ranges/time-gaps", time_ranges_preserve_gaps);
    g_test_add_func("/buffered-ranges/percent-duration", percent_bounds_need_a_duration);
    g_test_add_func("/buffered-ranges/unknown-and-empty", fill_level_and_byte_offsets_do_not_imply_time_ranges);
    return g_test_run();
}
