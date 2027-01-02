/*
 * Drive the real JNI handle, visibility observer and image updates without creating an
 * NSApplication or adding an item to the user's menu bar. Run with run_availability_test.sh.
 */
#import "nucleus_tray_macos.m"
#include <assert.h>

@interface TestStatusItem : NSObject
@property(nonatomic, getter=isVisible) BOOL visible;
@property(nonatomic, strong) NSObject *image;
@end

@implementation TestStatusItem
- (id)button { return self; }
@end

static BOOL available(jlong handle)
{
    return BRIDGE(nativeIsAvailable)(NULL, NULL, handle) == JNI_TRUE;
}

int main(void)
{
    @autoreleasepool {
        jlong handle = BRIDGE(nativeCreateTray)(NULL, NULL);
        jlong other = BRIDGE(nativeCreateTray)(NULL, NULL);
        NTTray *tray = nt_tray(handle);
        assert(!available(0) && !available(handle));

        TestStatusItem *item = [TestStatusItem new];
        [tray setValue:item forKey:@"item"];
        [item addObserver:tray forKeyPath:@"visible" options:NSKeyValueObservingOptionNew context:NULL];
        item.visible = YES;
        assert(!available(handle)); /* no image */
        [tray setValue:[NSObject new] forKey:@"icon"];
        [tray refreshImage];
        assert(available(handle) && !available(other));
        item.visible = NO;
        assert(!available(handle));
        item.visible = YES;
        assert(available(handle));

        /* The main thread does not pump. Both a read and disposal must still complete. */
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{
            assert(available(handle));
            BRIDGE(nativeDispose)(NULL, NULL, handle);
            dispatch_semaphore_signal(done);
        });
        assert(dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) == 0);
        /* The handle has been released. Only our strong reference to the tray is safe here. */
        assert(![tray isAvailable]);
        [item removeObserver:tray forKeyPath:@"visible"];
        [tray setValue:nil forKey:@"item"];
        BRIDGE(nativeDispose)(NULL, NULL, other);
        assert(NSApp == nil);
    }
    puts("PASS: macOS tray availability");
    return 0;
}
