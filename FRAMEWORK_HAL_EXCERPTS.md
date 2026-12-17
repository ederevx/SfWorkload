# Framework and HAL excerpts supporting the workload design

These are excerpts from the local `lineage-24.4.19` checkout
(`/home/ederevx/roms/lineage-24-4-19`). They establish the public APIs, the
APP/GAME tag remap, HWUI's own session behavior, and the power HAL interface.
They do not assert that a particular device's vendor Power HAL implements
hardware hint processing; that remains a device/runtime check.

## 1. Public PerformanceHintManager API

`frameworks/base/core/java/android/os/PerformanceHintManager.java`

- Line 60: `public long getPreferredUpdateRateNanos()`
- Lines 78-92: `createHintSession(int[] tids, long initialTargetWorkDurationNanos)`
  validates non-empty tids and positive target, returns `null` when unsupported,
  otherwise a `Session`.
  ```java
  @Nullable
  public Session createHintSession(@NonNull int[] tids, long initialTargetWorkDurationNanos) {
      Objects.requireNonNull(tids, "tids cannot be null");
      if (tids.length == 0) {
          throw new IllegalArgumentException("thread id list can't be empty.");
      }
      Preconditions.checkArgumentPositive(initialTargetWorkDurationNanos,
              "the hint target duration should be positive.");
      long nativeSessionPtr = nativeCreateSession(mNativeManagerPtr, tids,
              initialTargetWorkDurationNanos);
      if (nativeSessionPtr == 0) return null;
      return new Session(nativeSessionPtr);
  }
  ```
- Lines 109-122: `Session` Javadoc states threads must be long-lived, target is
  specified at creation, and the client is expected to call
  `reportActualWorkDuration` each cycle.
- Lines 221-235: `reportActualWorkDuration(long actualDurationNanos)` requires a
  positive duration and forwards to native.
  ```java
  public void reportActualWorkDuration(long actualDurationNanos) {
      Preconditions.checkArgumentPositive(actualDurationNanos, "the actual duration should"
              + " be positive.");
      nativeReportActualWorkDuration(mNativeSessionPtr, actualDurationNanos);
  }
  ```
- Lines 237-247: `close()` ends the session.

The workload uses exactly these public methods (`getPreferredUpdateRateNanos`,
`createHintSession`, `reportActualWorkDuration`, `close`); it does not call
hidden `SessionTag` or config creation APIs.

## 2. Framework service and APP/GAME tag remap

`frameworks/base/services/core/java/com/android/server/power/hint/HintManagerService.java`

- Lines 1331-1336: service rejects unsupported devices with
  `UnsupportedOperationException("PowerHintSessions are not supported!")`.
- Lines 1341-1377: validates non-empty tids and each tid belongs to the calling
  UID's thread group.
- Line 1397: `tag = updateSessionTag(tag, callingUid);`
- Lines 1401-1427: calls `halCreateHintSessionWithConfig` if supported, else
  falls back to `halCreateHintSession(callingTgid, callingUid, tids,
  durationNanos)`; unsupported HAL becomes `UnsupportedOperationException`.
- Lines 2173-2191: `reportActualWorkDuration` requires positive durations and
  forwards to `halReportActualWorkDuration`.
- Lines 2023-2041 and 2068-2075: public APP tag is remapped by installed
  application category:
  ```java
  private @SessionTag int updateSessionTag(@SessionTag int incomingTag, int callingUid) {
      if (useSysuiSessionTag() && (isUidSysui(callingUid) || isUidLauncher(callingUid))) {
          return SessionTag.SYSUI;
      }
      if (incomingTag != SessionTag.APP) {
          return incomingTag;
      }
      return switch (getUidApplicationCategory(callingUid)) {
          case ApplicationInfo.CATEGORY_GAME -> SessionTag.GAME;
          case ApplicationInfo.CATEGORY_UNDEFINED -> SessionTag.APP;
          default -> SessionTag.APP;
      };
  }

  private int getUidApplicationCategory(int uid) {
      try {
          final String packageName = mPackageManager.getNameForUid(uid);
          final ApplicationInfo applicationInfo =
                  mPackageManager.getApplicationInfo(packageName, PackageManager.MATCH_ALL);
          return applicationInfo.category;
      } catch (PackageManager.NameNotFoundException e) {
          return ApplicationInfo.CATEGORY_UNDEFINED;
      }
  }
  ```
  Thus the separate `android:appCategory="game"` package is what causes a
  normal public session to be tagged `GAME`; the workload does not select a
  hidden tag itself.

## 3. HWUI framework session behavior

`frameworks/base/libs/hwui/renderthread/HintSessionWrapper.cpp`

- Lines 95-139: `init()` collects `CommonPool` tids plus the UI and RenderThread
  tids, then creates the HWUI session with `SessionTag::HWUI`.
  ```cpp
  mPermanentSessionTids = CommonPool::getThreadIds();
  mPermanentSessionTids.push_back(mUiThreadId);
  mPermanentSessionTids.push_back(mRenderThreadId);
  ...
  mHintSessionFuture = CommonPool::async([=, this, tids = mPermanentSessionTids] {
      return mBinding->createSessionInternal(manager, tids.data(), tids.size(),
                                             targetDurationNanos, SessionTag::HWUI);
  });
  ```
- Lines 154-161: framework reports actual work duration from HWUI.
- `frameworks/base/libs/hwui/renderthread/CanvasContext.cpp` lines 915-924:
  after drawing, HWUI updates target duration and reports the calculated actual
  frame work duration through `mHintSessionWrapper`.
  ```cpp
  mHintSessionWrapper->updateTargetWorkDuration(
          mCurrentFrameInfo->get(FrameInfoIndex::WorkloadTarget));
  if (didDraw) {
      ...
      mHintSessionWrapper->reportActualWorkDuration(actualDuration);
  }
  ```
Therefore a hardware-accelerated View drawn by the framework RenderThread
drives the HWUI session without the APK creating an explicit session.

## 4. Power HAL interface

`hardware/interfaces/power/aidl/android/hardware/power/IPower.aidl`

- Lines 95-106: `IPowerHintSession createHintSession(in int tgid, in int uid,
  in int[] threadIds, in long durationNanos);`
- Lines 108-115: `long getHintSessionPreferredRate();`
- Lines 117-132: `createHintSessionWithConfig(..., in SessionTag tag, out
  SessionConfig config);`

`hardware/interfaces/power/aidl/android/hardware/power/IPowerHintSession.aidl`
line 46: `oneway void reportActualWorkDuration(in WorkDuration[] durations);`.

`hardware/interfaces/power/aidl/default/Power.cpp` lines 82-100 and
`PowerHintSession.cpp` lines 40-70 are the reference example implementation:
it accepts non-empty tids and returns success, with no-op hint/report handling.
This confirms the HAL surface exists in the tree, but a device's actual vendor
Power HAL must implement the behavior for real frequency/core control.
