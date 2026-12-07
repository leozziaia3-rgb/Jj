package com.aistudio.gestocam.vnxrkq.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aistudio.gestocam.vnxrkq.model.GestureType
import com.aistudio.gestocam.vnxrkq.model.NormalizedPoint
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * MediaPipe HandLandmarker powered by async RunningMode.LIVE_STREAM + full-frame temporal tracking +
 * metric 3D worldLandmarks + Left/Right handedness + handedness-aware 21-joint One-Euro smoothing.
 */
class MediaPipeHandEngine {
  private data class PendingAsyncRequest(
    val timestampMs: Long,
    val nowMs: Long,
    val enableBimanual: Boolean,
    val enableAirPush: Boolean,
    val mirrorHorizontal: Boolean,
    val onComplete: (MediaPipeFrameOutput?) -> Unit,
    val onImageReleased: () -> Unit,
    val callbackInvoked: AtomicBoolean = AtomicBoolean(false),
    val imageReleased: AtomicBoolean = AtomicBoolean(false),
  ) {
    fun notifyCompleteOnce(output: MediaPipeFrameOutput?) {
      if (callbackInvoked.compareAndSet(false, true)) {
        onComplete(output)
      }
    }

    fun notifyImageReleasedOnce() {
      if (imageReleased.compareAndSet(false, true)) {
        onImageReleased()
      }
    }
  }

  private val detectorLock = Any()
  private val requestsLock = Any()
  @Volatile private var handLandmarker: HandLandmarker? = null
  @Volatile private var loadedGeneration = -1
  @Volatile private var missingModelGeneration = -1
  @Volatile private var failedInit = false
  @Volatile private var lastFailedInitMs = 0L
  @Volatile private var forceCpuDelegate = false
  @Volatile private var activeDelegate = Delegate.CPU
  @Volatile private var runtimeGpuFailurePending = false
  @Volatile private var closed = false
  private val closing = AtomicBoolean(false)
  private var lastVideoTimestampMs = 0L
  private var lastInputW = 0
  private var lastInputH = 0

  private val inFlightRequests = LinkedHashMap<Long, PendingAsyncRequest>()
  private var latestSubmittedTimestampMs = 0L
  private val pendingStateReset = AtomicBoolean(false)
  private val leftHandSmoother = HandSkeletonSmoother()
  private val rightHandSmoother = HandSkeletonSmoother()
  private val primaryFallbackSmoother = HandSkeletonSmoother()
  private val secondaryFallbackSmoother = HandSkeletonSmoother()
  private var secondHandMissingSinceMs = 0L
  private var mpMissSinceMs = 0L

  // Sliding history for Z-axis air push detection (includes centroid bounds against sideways swipes)
  private data class DepthSample(
    val timeMs: Long,
    val palmSpan: Float,
    val avgZ: Float,
    val cx: Float,
    val cy: Float,
  )
  private val depthHistory = ArrayDeque<DepthSample>()
  private var lastAirPushMs = Long.MIN_VALUE / 4

  // Sliding history for bimanual 2-hand spread/pinch distance
  private data class BimanualSample(val timeMs: Long, val centerDist: Float)
  private val bimanualHistory = ArrayDeque<BimanualSample>()
  private var lastBimanualMs = Long.MIN_VALUE / 4

  private val preloadInFlight = AtomicBoolean(false)

  fun isReady(): Boolean =
    !closed && !closing.get() && handLandmarker != null && loadedGeneration == HandModelManager.modelGeneration

  /** Signals immediate teardown without waiting on [detectorLock] so ongoing inits abort fast. */
  fun beginClose() {
    closing.set(true)
  }

  fun triggerAsyncPreload(context: Context) {
    if (closed || closing.get() || isReady()) return
    val gen = HandModelManager.modelGeneration
    if (handLandmarker == null && missingModelGeneration == gen) return
    val nowMs = SystemClock.elapsedRealtime()
    if (failedInit && loadedGeneration == gen && nowMs - lastFailedInitMs < FAILED_INIT_RETRY_MS) {
      return
    }
    if (!preloadInFlight.compareAndSet(false, true)) return
    val appCtx = context.applicationContext
    preloadExecutor.execute {
      try {
        ensureLoaded(appCtx)
      } finally {
        preloadInFlight.set(false)
      }
    }
  }

  fun ensureLoaded(context: Context): Boolean {
    if (closed || closing.get()) return false
    val drained = mutableListOf<PendingAsyncRequest>()
    val ready =
      synchronized(detectorLock) {
        ensureLoadedLocked(context, drained)
      }
    drained.forEach { req ->
      req.notifyImageReleasedOnce()
      req.notifyCompleteOnce(null)
    }
    return ready
  }

  private fun ensureLoadedLocked(
    context: Context,
    drainedOut: MutableList<PendingAsyncRequest>,
  ): Boolean {
    if (closed || closing.get()) return false
    val gen = HandModelManager.modelGeneration
    if (handLandmarker != null && loadedGeneration == gen) return true
    if (handLandmarker == null && missingModelGeneration == gen) return false
    val nowMs = SystemClock.elapsedRealtime()
    if (failedInit && loadedGeneration == gen && nowMs - lastFailedInitMs < FAILED_INIT_RETRY_MS) {
      return false
    }

    val buffer = HandModelManager.loadModelBuffer(context)
    if (buffer == null) {
      closeDetectorOnlyLocked(drainedOut)
      loadedGeneration = gen
      missingModelGeneration = gen
      failedInit = false
      lastVideoTimestampMs = 0L
      return false
    }
    missingModelGeneration = -1
    closeDetectorOnlyLocked(drainedOut)
    if (closed || closing.get()) return false
    loadedGeneration = gen
    lastVideoTimestampMs = 0L

    val (created, chosenDelegate) =
      synchronized(gpuLifecycleLock) {
        if (closed || closing.get()) {
          null to Delegate.CPU
        } else {
          val gpuInstance =
            if (!forceCpuDelegate) {
              runCatching { buildLandmarker(context, buffer, Delegate.GPU) }.getOrNull()
            } else {
              null
            }
          val instance: HandLandmarker?
          val delegateUsed: Delegate
          if (gpuInstance != null) {
            instance = gpuInstance
            delegateUsed = Delegate.GPU
          } else {
            delegateUsed = Delegate.CPU
            instance =
              runCatching {
                  buffer.rewind()
                  buildLandmarker(context, buffer, Delegate.CPU)
                }
                .getOrNull()
          }
          if (instance != null && (closed || closing.get())) {
            runCatching { instance.close() }
            null to delegateUsed
          } else {
            instance to delegateUsed
          }
        }
      }

    return if (created != null) {
      activeDelegate = chosenDelegate
      runtimeGpuFailurePending = false
      handLandmarker = created
      failedInit = false
      true
    } else {
      if (!closed && !closing.get()) {
        failedInit = true
        lastFailedInitMs = nowMs
      }
      false
    }
  }

  private fun buildLandmarker(
    context: Context,
    modelBuffer: java.nio.ByteBuffer,
    delegate: Delegate,
  ): HandLandmarker {
    val baseOptions =
      BaseOptions.builder()
        .setModelAssetBuffer(modelBuffer)
        .setDelegate(delegate)
        .build()

    val options =
      HandLandmarker.HandLandmarkerOptions.builder()
        .setBaseOptions(baseOptions)
        .setRunningMode(RunningMode.LIVE_STREAM)
        .setNumHands(1)
        .setMinHandDetectionConfidence(0.42f)
        .setMinHandPresenceConfidence(0.40f)
        .setMinTrackingConfidence(0.30f)
        .setResultListener { result, inputImage ->
          onLiveStreamResult(result, inputImage)
        }
        .setErrorListener { error ->
          handleLiveStreamError(error)
        }
        .build()

    return HandLandmarker.createFromOptions(context, options)
  }

  private fun handleLiveStreamError(error: RuntimeException?) {
    Log.w(TAG, "MediaPipe LIVE_STREAM runtime error (delegate=$activeDelegate)", error)
    if (activeDelegate == Delegate.GPU && !closed && !closing.get()) {
      forceCpuDelegate = true
      runtimeGpuFailurePending = true
    }
    val target =
      synchronized(requestsLock) {
        // Prefer oldest live un-invoked un-released frame before falling back to any un-released frame.
        val entry =
          inFlightRequests.entries.firstOrNull {
            !it.value.imageReleased.get() && !it.value.callbackInvoked.get()
          }
            ?: inFlightRequests.entries.firstOrNull { !it.value.imageReleased.get() }
            ?: inFlightRequests.entries.firstOrNull()
        entry?.also { inFlightRequests.remove(it.key) }?.value
      }
    target?.notifyImageReleasedOnce()
    target?.notifyCompleteOnce(null)
  }

  /**
   * Submits an upright frame asynchronously to MediaPipe LIVE_STREAM.
   * Returns true if submitted (callback [onComplete] and lease release [onImageReleased] are
   * guaranteed to fire once); returns false immediately without invoking [onComplete] or
   * [onImageReleased] if the engine is not loaded or already closed.
   */
  fun detectAsync(
    uprightBitmap: Bitmap,
    nowMs: Long,
    enableBimanual: Boolean,
    mirrorHorizontal: Boolean,
    contextForReinit: Context? = null,
    enableAirPush: Boolean = false,
    onImageReleased: () -> Unit = {},
    onComplete: (MediaPipeFrameOutput?) -> Unit,
  ): Boolean {
    if (closed || closing.get()) return false
    val drainedOnReinit = mutableListOf<PendingAsyncRequest>()
    val superseded = mutableListOf<PendingAsyncRequest>()
    val timedOut = mutableListOf<PendingAsyncRequest>()
    var failedReq: PendingAsyncRequest? = null
    var submitted = false

    synchronized(detectorLock) {
      if (!closed && !closing.get() && !uprightBitmap.isRecycled) {
        val hasHardNativeStall =
          synchronized(requestsLock) {
            inFlightRequests.values.any { nowMs - it.nowMs > HARD_NATIVE_STALL_MS }
          }
        if (
          contextForReinit != null &&
            handLandmarker != null &&
            (hasHardNativeStall || runtimeGpuFailurePending)
        ) {
          runtimeGpuFailurePending = false
          closeDetectorOnlyLocked(drainedOnReinit)
          triggerAsyncPreload(contextForReinit)
        }

        val detector = handLandmarker
        if (detector != null && !closed && !closing.get()) {
          if (
            lastInputW != 0 &&
              (lastInputW != uprightBitmap.width || lastInputH != uprightBitmap.height)
          ) {
            pendingStateReset.set(true)
          }
          lastInputW = uprightBitmap.width
          lastInputH = uprightBitmap.height

          val monotonicTs =
            if (nowMs <= lastVideoTimestampMs) lastVideoTimestampMs + 1L else nowMs
          lastVideoTimestampMs = monotonicTs

          val req =
            PendingAsyncRequest(
              timestampMs = monotonicTs,
              nowMs = nowMs,
              enableBimanual = enableBimanual,
              enableAirPush = enableAirPush,
              mirrorHorizontal = mirrorHorizontal,
              onComplete = onComplete,
              onImageReleased = onImageReleased,
            )

          synchronized(requestsLock) {
            for ((_, existing) in inFlightRequests) {
              if (!existing.callbackInvoked.get()) {
                if (nowMs - existing.nowMs > SOFT_CALLBACK_TIMEOUT_MS) {
                  timedOut.add(existing)
                } else {
                  superseded.add(existing)
                }
              }
            }
            // Keep timed-out entries in [inFlightRequests] until MediaPipe's native callback,
            // error listener, or [closeDetectorOnlyLocked] releases the underlying MPImage/Bitmap.
            // This preserves strict FIFO alignment for ErrorListener and avoids Bitmap corruption.
            latestSubmittedTimestampMs = monotonicTs
            inFlightRequests[monotonicTs] = req
          }

          var mpImage: MPImage? = null
          try {
            mpImage = BitmapImageBuilder(uprightBitmap).build()
            detector.detectAsync(mpImage, monotonicTs)
            submitted = true
          } catch (_: Throwable) {
            runCatching { mpImage?.close() }
            synchronized(requestsLock) {
              inFlightRequests.remove(monotonicTs)
            }
            failedReq = req
            submitted = true
          }
        }
      }
    }

    drainedOnReinit.forEach {
      it.notifyImageReleasedOnce()
      it.notifyCompleteOnce(null)
    }
    superseded.forEach { it.notifyCompleteOnce(null) }
    timedOut.forEach { it.notifyCompleteOnce(null) }
    failedReq?.let {
      it.notifyImageReleasedOnce()
      it.notifyCompleteOnce(null)
    }
    return submitted
  }

  private fun onLiveStreamResult(result: HandLandmarkerResult, inputImage: MPImage) {
    runCatching { inputImage.close() }
    val resultTs = result.timestampMs()
    var req: PendingAsyncRequest? = null
    var isSuperseded = false
    synchronized(requestsLock) {
      req = inFlightRequests.remove(resultTs)
      val matched = req
      isSuperseded =
        matched == null ||
          matched.timestampMs != latestSubmittedTimestampMs ||
          matched.callbackInvoked.get()
    }
    val matchedReq = req ?: return
    matchedReq.notifyImageReleasedOnce()
    if (isSuperseded) {
      matchedReq.notifyCompleteOnce(null)
      return
    }
    val output =
      runCatching {
          processLandmarkerResult(
            result = result,
            nowMs = matchedReq.nowMs,
            enableBimanual = matchedReq.enableBimanual,
            enableAirPush = matchedReq.enableAirPush,
            mirrorHorizontal = matchedReq.mirrorHorizontal,
          )
        }
        .getOrNull()
    matchedReq.notifyCompleteOnce(output)
  }

  private fun smootherForHandSide(side: String?, isPrimary: Boolean): HandSkeletonSmoother =
    when (side) {
      "Izq." -> leftHandSmoother
      "Der." -> rightHandSmoother
      else -> if (isPrimary) primaryFallbackSmoother else secondaryFallbackSmoother
    }

  @Synchronized
  private fun processLandmarkerResult(
    result: HandLandmarkerResult,
    nowMs: Long,
    enableBimanual: Boolean,
    enableAirPush: Boolean,
    mirrorHorizontal: Boolean,
  ): MediaPipeFrameOutput? {
    if (pendingStateReset.compareAndSet(true, false)) {
      resetTransientStates()
    }
    val allHands = result.landmarks()
    val firstHand = allHands.firstOrNull()
    if (firstHand == null || firstHand.size < 21) {
      if (mpMissSinceMs == 0L) {
        mpMissSinceMs = nowMs
      }
      if (nowMs - mpMissSinceMs >= MP_MISS_GRACE_MS) {
        resetTransientStates()
      }
      return null
    }
    mpMissSinceMs = 0L

    val rawHandedness =
      result.handedness().firstOrNull()?.firstOrNull()?.categoryName()
    val resolvedHandSide = mapHandednessLabel(rawHandedness, mirrorHorizontal)

    // Always analyze full upright frames so MediaPipe LIVE_STREAM keeps its internal temporal tracker.
    fun mapX(x: Float): Float = x.coerceIn(0f, 1f)
    fun mapY(y: Float): Float = y.coerceIn(0f, 1f)

    val mapped3d =
      firstHand.map { lm ->
        Landmark3D(
          x = mapX(lm.x()),
          y = mapY(lm.y()),
          z = lm.z(),
        )
      }

    val worldFirst =
      result.worldLandmarks().firstOrNull()?.takeIf { it.size >= 21 }?.map { lm ->
        Landmark3D(lm.x(), lm.y(), lm.z())
      }

    val rawAnalysis =
      classify21Landmarks(
        landmarks3d = mapped3d,
        worldLandmarks3d = worldFirst,
        primaryHandSide = resolvedHandSide,
      )
    val primarySmoother = smootherForHandSide(resolvedHandSide, isPrimary = true)
    val smoothedPts = primarySmoother.smooth(rawAnalysis.points21, nowMs)
    val smoothedWrist = smoothedPts.getOrElse(0) { rawAnalysis.palmCenter }
    val smoothedIndexMcp = smoothedPts.getOrElse(5) { rawAnalysis.indexMcp }
    val smoothedIndexTip = smoothedPts.getOrElse(8) { rawAnalysis.primaryIndexTip }
    val smoothedMiddleMcp = smoothedPts.getOrElse(9) { rawAnalysis.palmCenter }
    val smoothedMiddleTip = smoothedPts.getOrElse(12) { rawAnalysis.twoFingerCenter }
    val smoothedPalmCenter =
      NormalizedPoint(
        x = (smoothedWrist.x + smoothedMiddleMcp.x) * 0.5f,
        y = (smoothedWrist.y + smoothedMiddleMcp.y) * 0.5f,
      )
    val smoothedTwoFingerCenter =
      NormalizedPoint(
        x = ((((smoothedIndexTip.x + smoothedMiddleTip.x) * 0.5f) * 0.75f) + (((smoothedIndexMcp.x + smoothedMiddleMcp.x) * 0.5f) * 0.25f)).coerceIn(0f, 1f),
        y = ((((smoothedIndexTip.y + smoothedMiddleTip.y) * 0.5f) * 0.75f) + (((smoothedIndexMcp.y + smoothedMiddleMcp.y) * 0.5f) * 0.25f)).coerceIn(0f, 1f),
      )
    val analysis =
      rawAnalysis.copy(
        points21 = smoothedPts,
        primaryIndexTip = smoothedIndexTip,
        indexMcp = smoothedIndexMcp,
        middleMcp = smoothedMiddleMcp,
        rawIndexTip = rawAnalysis.primaryIndexTip,
        rawIndexMcp = rawAnalysis.indexMcp,
        rawMiddleMcp = rawAnalysis.middleMcp,
        palmCenter = smoothedPalmCenter,
        twoFingerCenter = smoothedTwoFingerCenter,
      )

    // Secondary hand (if present) for HUD & bimanual gestures with handedness-consistent smoothing
    val secondHand = allHands.getOrNull(1)?.takeIf { it.size >= 21 }
    val secondaryPoints =
      if (secondHand != null) {
        secondHandMissingSinceMs = 0L
        val rawSecondHandedness =
          result.handedness().getOrNull(1)?.firstOrNull()?.categoryName()
        val resolvedSecondSide = mapHandednessLabel(rawSecondHandedness, mirrorHorizontal)
        val rawSecondPts = secondHand.map { lm -> NormalizedPoint(mapX(lm.x()), mapY(lm.y())) }
        val secondSmoother =
          if (resolvedSecondSide != null && resolvedSecondSide != resolvedHandSide) {
            smootherForHandSide(resolvedSecondSide, isPrimary = false)
          } else {
            secondaryFallbackSmoother
          }
        secondSmoother.smooth(rawSecondPts, nowMs)
      } else {
        if (secondHandMissingSinceMs == 0L) {
          secondHandMissingSinceMs = nowMs
        }
        if (nowMs - secondHandMissingSinceMs >= MP_MISS_GRACE_MS) {
          secondaryFallbackSmoother.reset()
        }
        emptyList()
      }

    var detectedBimanual: GestureType? = null
    if (enableBimanual && secondHand != null) {
      val h0CenterX = (mapped3d[0].x + mapped3d[9].x) * 0.5f
      val h0CenterY = (mapped3d[0].y + mapped3d[9].y) * 0.5f
      val h1CenterX = (mapX(secondHand[0].x()) + mapX(secondHand[9].x())) * 0.5f
      val h1CenterY = (mapY(secondHand[0].y()) + mapY(secondHand[9].y())) * 0.5f
      val centerDist = hypot(h0CenterX - h1CenterX, h0CenterY - h1CenterY)

      bimanualHistory.addLast(BimanualSample(nowMs, centerDist))
      while (bimanualHistory.isNotEmpty() && nowMs - bimanualHistory.first().timeMs > 420L) {
        bimanualHistory.removeFirst()
      }
      if (bimanualHistory.size >= 4 && nowMs - lastBimanualMs > 1100L) {
        val oldest = bimanualHistory.first()
        val delta = centerDist - oldest.centerDist
        val ratio = centerDist / oldest.centerDist.coerceAtLeast(0.08f)
        detectedBimanual =
          when {
            delta > 0.16f && ratio > 1.40f -> GestureType.BIMANUAL_SPREAD
            delta < -0.16f && ratio < 0.65f -> GestureType.BIMANUAL_PINCH
            else -> null
          }
        if (detectedBimanual != null) {
          lastBimanualMs = nowMs
          bimanualHistory.clear()
        }
      }
    } else {
      bimanualHistory.clear()
    }

    // Z-axis air push detection (skipped completely unless AIR_PUSH is explicitly mapped)
    var airPush = false
    if (enableAirPush) {
      val palmCx = (mapped3d[0].x + mapped3d[9].x) * 0.5f
      val palmCy = (mapped3d[0].y + mapped3d[9].y) * 0.5f
      depthHistory.addLast(DepthSample(nowMs, analysis.palmSpan, analysis.avgZ, palmCx, palmCy))
      while (depthHistory.isNotEmpty() && nowMs - depthHistory.first().timeMs > 320L) {
        depthHistory.removeFirst()
      }
      if (
        depthHistory.size >= 4 &&
          analysis.fingerCount >= 4 &&
          !analysis.isPinched &&
          nowMs - lastAirPushMs > 950L
      ) {
        val oldest = depthHistory.first()
        val lateralShift = hypot(palmCx - oldest.cx, palmCy - oldest.cy)
        if (oldest.palmSpan >= 0.055f && lateralShift < 0.14f) {
          val spanGrowth = analysis.palmSpan / oldest.palmSpan.coerceAtLeast(0.03f)
          val zDelta = analysis.avgZ - oldest.avgZ
          if ((spanGrowth > 1.42f && zDelta < -0.02f) || spanGrowth > 1.56f) {
            airPush = true
            lastAirPushMs = nowMs
            depthHistory.clear()
          }
        }
      }
    } else if (depthHistory.isNotEmpty()) {
      depthHistory.clear()
    }

    return MediaPipeFrameOutput(
      analysis = analysis,
      secondaryHandPoints = secondaryPoints,
      handsDetectedCount = allHands.size,
      primaryHandSide = resolvedHandSide,
      airPushDetected = airPush,
      bimanualGesture = detectedBimanual,
    )
  }

  @Synchronized
  fun resetTransientStates() {
    mpMissSinceMs = 0L
    secondHandMissingSinceMs = 0L
    depthHistory.clear()
    bimanualHistory.clear()
    leftHandSmoother.reset()
    rightHandSmoother.reset()
    primaryFallbackSmoother.reset()
    secondaryFallbackSmoother.reset()
  }

  @VisibleForTesting
  internal fun smoothBimanualForTest(
    primaryPoints: List<NormalizedPoint>,
    primarySide: String?,
    secondaryPoints: List<NormalizedPoint>,
    secondarySide: String?,
    nowMs: Long,
  ): Pair<List<NormalizedPoint>, List<NormalizedPoint>> {
    val firstSmoothed = smootherForHandSide(primarySide, isPrimary = true).smooth(primaryPoints, nowMs)
    val secondSmoother =
      if (secondarySide != null && secondarySide != primarySide) {
        smootherForHandSide(secondarySide, isPrimary = false)
      } else {
        secondaryFallbackSmoother
      }
    val secondSmoothed = secondSmoother.smooth(secondaryPoints, nowMs)
    return firstSmoothed to secondSmoothed
  }

  @VisibleForTesting
  internal fun simulateGpuRuntimeErrorForTest() {
    activeDelegate = Delegate.GPU
    handleLiveStreamError(RuntimeException("Simulated GPU delegate failure"))
  }

  @VisibleForTesting
  internal fun isCpuDelegateForcedForTest(): Boolean = forceCpuDelegate

  @VisibleForTesting
  internal fun hasRuntimeGpuFallbackPendingForTest(): Boolean = runtimeGpuFailurePending

  private fun closeDetectorOnlyLocked(drainedOut: MutableList<PendingAsyncRequest>) {
    val toClose = handLandmarker
    handLandmarker = null
    if (toClose != null) {
      synchronized(gpuLifecycleLock) {
        runCatching { toClose.close() }
      }
    }
    pendingStateReset.set(true)
    synchronized(requestsLock) {
      drainedOut.addAll(inFlightRequests.values)
      inFlightRequests.clear()
      latestSubmittedTimestampMs = 0L
    }
  }

  fun close() {
    closing.set(true)
    val drained = mutableListOf<PendingAsyncRequest>()
    synchronized(detectorLock) {
      closed = true
      closeDetectorOnlyLocked(drained)
      lastVideoTimestampMs = 0L
      lastInputW = 0
      lastInputH = 0
    }
    drained.forEach {
      it.notifyImageReleasedOnce()
      it.notifyCompleteOnce(null)
    }
    resetTransientStates()
  }

  companion object {
    private const val TAG = "MediaPipeHandEngine"
    private val gpuLifecycleLock = Any()
    private val preloadExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "GestoCam-MP-Preload").apply { isDaemon = true }
      }
    private const val FAILED_INIT_RETRY_MS = 4000L
    private const val SOFT_CALLBACK_TIMEOUT_MS = 5000L
    private const val HARD_NATIVE_STALL_MS = 12000L
    private const val MP_MISS_GRACE_MS = 160L
    const val METRIC_PINCH_THRESHOLD_CM = HandLandmarkerClassifier.METRIC_PINCH_THRESHOLD_CM

    /** Standard MediaPipe 21-point hand skeleton bone edges. */
    val HAND_CONNECTIONS: List<Pair<Int, Int>>
      get() = HandLandmarkerClassifier.HAND_CONNECTIONS

    fun mapHandednessLabel(rawCategory: String?, mirrorHorizontal: Boolean): String? =
      HandLandmarkerClassifier.mapHandednessLabel(rawCategory, mirrorHorizontal)

    fun phalanxStraightnessCos3D(a: Landmark3D, b: Landmark3D, c: Landmark3D): Float =
      HandLandmarkerClassifier.phalanxStraightnessCos3D(a, b, c)

    fun classify21Landmarks(
      landmarks3d: List<Landmark3D>,
      worldLandmarks3d: List<Landmark3D>? = null,
      primaryHandSide: String? = null,
    ): HandPoseAnalysis =
      HandLandmarkerClassifier.classify21Landmarks(landmarks3d, worldLandmarks3d, primaryHandSide)
  }
}
