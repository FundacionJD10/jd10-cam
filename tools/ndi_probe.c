// Mac-side test tool: lists NDI sources and, optionally, receives from one for N seconds
// reporting resolution and frame rate.
//
// Build: cc -O2 -I app/src/main/cpp/ndi/include tools/ndi_probe.c -L/usr/local/lib -lndi -o build/ndi_probe
// Usage: ./build/ndi_probe                       (list sources for 5 s)
//        ./build/ndi_probe "Pixel 10" 10         (receive from the first source containing "Pixel 10" for 10 s)
//        ./build/ndi_probe "Pixel 10" 60 watch   (like a long-lived receiver, e.g. OBS: print fps every second)
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <time.h>
#include <Processing.NDI.Lib.h>

static double now_s(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

int main(int argc, char** argv) {
    if (!NDIlib_initialize()) { fprintf(stderr, "NDI init failed\n"); return 1; }
    const char* match = argc > 1 ? argv[1] : NULL;
    int seconds = argc > 2 ? atoi(argv[2]) : 10;

    NDIlib_find_instance_t finder = NDIlib_find_create_v2(NULL);
    const NDIlib_source_t* sources = NULL;
    uint32_t count = 0;
    const NDIlib_source_t* chosen = NULL;
    double start = now_s();
    while (now_s() - start < 8 && !chosen) {
        NDIlib_find_wait_for_sources(finder, 1000);
        sources = NDIlib_find_get_current_sources(finder, &count);
        if (!match) continue;
        for (uint32_t i = 0; i < count; i++)
            if (strstr(sources[i].p_ndi_name, match)) { chosen = &sources[i]; break; }
    }
    printf("%u source(s):\n", count);
    for (uint32_t i = 0; i < count; i++)
        printf("  %s  [%s]\n", sources[i].p_ndi_name, sources[i].p_url_address ? sources[i].p_url_address : "");
    if (!match) return 0;
    if (!chosen) { printf("No source matching '%s'\n", match); return 2; }

    NDIlib_recv_create_v3_t rdesc = {0};
    rdesc.source_to_connect_to = *chosen;
    rdesc.color_format = NDIlib_recv_color_format_UYVY_BGRA;
    rdesc.bandwidth = NDIlib_recv_bandwidth_highest;
    rdesc.allow_video_fields = false;
    NDIlib_recv_instance_t recv = NDIlib_recv_create_v3(&rdesc);
    printf("Receiving from %s for %d s...\n", chosen->p_ndi_name, seconds);

    const bool watch = argc > 3 && strcmp(argv[3], "watch") == 0;
    int secFrames = 0;
    double luma = -1;  // mean luma (0-255) of the last frame, sampled
    double secStart = now_s();
    int frames = 0, xres = 0, yres = 0, audioFrames = 0, metaFrames = 0;
    double first = 0, last = 0;
    start = now_s();
    while (now_s() - start < seconds) {
        NDIlib_video_frame_v2_t v;
        NDIlib_audio_frame_v3_t a;
        NDIlib_metadata_frame_t m;
        NDIlib_frame_type_e type = NDIlib_recv_capture_v3(recv, &v, &a, &m, 1000);
        if (type == NDIlib_frame_type_audio) { audioFrames++; NDIlib_recv_free_audio_v3(recv, &a); }
        if (type == NDIlib_frame_type_metadata) { metaFrames++; NDIlib_recv_free_metadata(recv, &m); }
        if (type == NDIlib_frame_type_video) {
            if (!frames) first = now_s();
            last = now_s();
            frames++;
            xres = v.xres; yres = v.yres;
            if (v.FourCC == NDIlib_FourCC_video_type_UYVY) {
                long sum = 0, n = 0;
                for (int y = 0; y < v.yres; y += 8)
                    for (int x = 1; x < v.xres * 2; x += 16) { sum += v.p_data[y * v.line_stride_in_bytes + x]; n++; }
                luma = n ? (double)sum / n : -1;
            }
            NDIlib_recv_free_video_v2(recv, &v);
            secFrames++;
        }
        if (watch && now_s() - secStart >= 1.0) {
            time_t t = time(NULL);
            char ts[16];
            strftime(ts, sizeof ts, "%H:%M:%S", localtime(&t));
            printf("%s  %2d fps  connections=%d  luma=%.0f\n", ts, secFrames, NDIlib_recv_get_no_connections(recv), luma);
            fflush(stdout);
            secFrames = 0;
            secStart = now_s();
        }
    }
    NDIlib_recv_performance_t total, dropped;
    NDIlib_recv_get_performance(recv, &total, &dropped);
    double fps = frames > 1 ? (frames - 1) / (last - first) : 0;
    printf("frames=%d  %dx%d  %.1f fps  dropped=%lld  audio_frames=%d (total reported %lld)  metadata=%d\n",
           frames, xres, yres, fps, (long long)dropped.video_frames, audioFrames,
           (long long)total.audio_frames, metaFrames);
    NDIlib_recv_destroy(recv);
    NDIlib_find_destroy(finder);
    NDIlib_destroy();
    return frames > 0 ? 0 : 3;
}
