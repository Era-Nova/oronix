#include "wlbridge_priv.h"
#include "upstream/host.h"
#include "oronix_wm_proto.h"

/* Copy input at the producer boundary. Surface hit-testing, implicit grabs
 * and capability changes all run on the display thread. */
static void device(int id, struct up_device_event event) {
    up_post((struct up_cmd){ .id = id, .type = UP_DEVICE, .device = event });
}

void wl_input_route_pointer_logical_c(int id, int popup, int kind, uint32_t ms, float x, float y, int arg) {
    (void)popup;
    device(id, (struct up_device_event){ .type = DEV_WM_POINTER, .kind = kind, .ms = ms,
                                         .x = x, .y = y, .detail = arg, .logical = true });
}

void wl_input_route_touch_logical_c(int id, int popup, int action, uint32_t ms, int pid, float x, float y) {
    (void)popup;
    int kind = action == ORWM_TOUCH_PTR_DOWN ? 0 : action == ORWM_TOUCH_PTR_UP ? 2 :
               action == ORWM_TOUCH_CANCEL ? 4 : action;
    device(id, (struct up_device_event){ .type = DEV_TOUCH, .kind = kind, .ms = ms,
                                         .x = x, .y = y, .detail = pid, .logical = true });
}

void wl_input_route_key_c(int id, uint32_t ms, int key, int state, int depressed, int locked) {
    up_post((struct up_cmd){ .id = id, .type = UP_KEY, .a = key, .b = state, .c = depressed,
                             .d = locked, .ms = ms });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointer(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                     jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)env; (void)cls; (void)popupId;
    device(winId, (struct up_device_event){ .type = DEV_POINTER, .kind = kind, .ms = timeMs,
                                            .x = x, .y = y, .detail = arg });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerRelative(JNIEnv *env, jclass cls, jint winId,
                                                             jfloat dx, jfloat dy, jlong timeUs) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_RELATIVE, .dx = dx, .dy = dy, .us = timeUs });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_UNLOCK });
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_caps(winId).constraint;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_caps(winId).gestures;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_caps(winId).pinch;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTouch(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_caps(winId).touch;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTablet(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_caps(winId).tablet;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTextInput(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_query(winId, UP_TEXT);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_query(winId, UP_ACTIVE);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerGesture(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint phase,
    jint timeMs, jint fingers, jfloat x, jfloat y, jfloat dx, jfloat dy,
    jfloat scale, jfloat rotation) {
    (void)env; (void)cls; (void)popupId;
    device(winId, (struct up_device_event){ .type = DEV_GESTURE, .kind = kind, .detail = phase, .value = fingers,
        .ms = timeMs, .scale = scale, .rotation = rotation, .x = x, .y = y, .dx = dx, .dy = dy });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeTablet(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                    jint kind, jint toolKind, jint timeMs,
                                                    jfloat x, jfloat y, jfloat pressure, jfloat distance,
                                                    jfloat tiltXDeg, jfloat tiltYDeg, jint buttons) {
    (void)env; (void)cls; (void)popupId;
    device(winId, (struct up_device_event){ .type = DEV_TABLET, .kind = kind, .detail = toolKind, .value = buttons,
        .ms = timeMs, .x = x, .y = y, .dx = tiltXDeg, .dy = tiltYDeg, .scale = pressure, .rotation = distance });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeTouch(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                   jint kind, jint timeMs, jint pid, jfloat x, jfloat y) {
    (void)env; (void)cls; (void)popupId;
    device(winId, (struct up_device_event){ .type = DEV_TOUCH, .kind = kind, .detail = pid, .ms = timeMs, .x = x, .y = y });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeKey(JNIEnv *env, jclass cls, jint winId,
                                                 jint timeMs, jint evdevKey, jint state,
                                                 jint modsDepressed, jint modsLocked) {
    (void)env; (void)cls;
    wl_input_route_key_c(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(JNIEnv *env, jclass cls,
                                                                 jint winId, jint virtMask) {
    (void)env; (void)cls;
    up_post((struct up_cmd){ .id = winId, .type = UP_MODIFIERS, .ms = now_ms(), .a = virtMask & WL_VIRT_MOD_MASK });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeImeKey(JNIEnv *env, jclass cls, jint winId, jint session,
                                                    jint key, jint mods, jint count) {
    (void)env; (void)cls;
    if (key <= 0 || count <= 0 || count > 64) return;
    up_post((struct up_cmd){ .id = winId, .type = UP_IME_KEY, .ms = now_ms(),
        .a = key, .b = mods & WL_VIRT_MOD_MASK, .c = count, .d = session });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeImeUpdate(JNIEnv *env, jclass cls, jint winId, jint session,
                                                       jint delBefore, jint delAfter,
                                                       jbyteArray jCommit, jbyteArray jPreedit,
                                                       jint preeditCursor) {
    (void)env; (void)cls;
    up_text(env, winId, session, delBefore, delAfter, jCommit, jPreedit, preeditCursor);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(JNIEnv *env, jclass cls,
                                                           jint winId, jboolean enabled) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_ENABLE, .kind = enabled });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(JNIEnv *env, jclass cls, jint mode) {
    (void)env; (void)cls;
    device(0, (struct up_device_event){ .type = DEV_STYLE, .kind = mode });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(JNIEnv *env, jclass cls,
                                                              jint winId, jint timeMs,
                                                              jfloat dxLog, jfloat dyLog) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_DELTA, .ms = timeMs, .dx = dxLog, .dy = dyLog });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(JNIEnv *env, jclass cls,
                                                                   jint winId, jint timeMs,
                                                                   jint button, jboolean down) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_BUTTON, .ms = timeMs, .kind = down, .detail = button });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(JNIEnv *env, jclass cls,
                                                                 jint winId, jint timeMs,
                                                                 jfloat vAxisLog, jfloat hAxisLog,
                                                                 jint axisFlags) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_AXIS, .ms = timeMs, .detail = axisFlags, .dx = vAxisLog, .dy = hAxisLog });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint discreteSteps) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_CTRL_WHEEL, .ms = timeMs, .detail = discreteSteps });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint kind, jint phase,
    jint timeMs, jint fingers, jfloat dxLog, jfloat dyLog,
    jfloat scale, jfloat rotation) {
    (void)env; (void)cls;
    device(winId, (struct up_device_event){ .type = DEV_GESTURE, .kind = kind, .detail = phase, .value = fingers,
        .ms = timeMs, .scale = scale, .rotation = rotation, .dx = dxLog, .dy = dyLog, .at_cursor = true });
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(JNIEnv *env, jclass cls,
                                                              jint winId, jfloatArray outXY) {
    (void)env; (void)cls;
    struct up_capabilities caps = up_caps(winId);
    jfloat xy[2] = { caps.x, caps.y };
    if (outXY && (*env)->GetArrayLength(env, outXY) >= 2) (*env)->SetFloatArrayRegion(env, outXY, 0, 2, xy);
    return caps.cursor;
}
