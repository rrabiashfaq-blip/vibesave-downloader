package com.vibesave.anime

import android.app.Activity
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback

class AdManager(
    private val activity: Activity,
    private val bannerContainer: FrameLayout
) {
    companion object {
        private const val TAG = "VibeSaveAds"
        private const val INTERSTITIAL_COOLDOWN_MS = 75_000L
    }

    private var adView: AdView? = null
    private var interstitialAd: InterstitialAd? = null
    private var isLoadingInterstitial = false
    private var lastInterstitialShownAt = 0L
    private var initialized = false

    val isTestMode: Boolean
        get() = activity.getString(R.string.admob_app_id).contains("3940256099942544")

    fun initialize(onReady: (() -> Unit)? = null) {
        if (initialized) {
            onReady?.invoke()
            return
        }
        try {
            MobileAds.initialize(activity) {
                initialized = true
                activity.runOnUiThread {
                    loadAdaptiveBanner()
                    preloadInterstitial()
                    onReady?.invoke()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "AdMob init error", e)
            onReady?.invoke()
        }
    }

    private fun computeAdaptiveAdSize(): AdSize {
        val density = activity.resources.displayMetrics.density
        val widthPixels = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.windowManager.currentWindowMetrics.bounds.width()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getMetrics(metrics)
            metrics.widthPixels
        }
        val adWidth = (widthPixels / density).toInt().coerceAtLeast(320)
        return AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, adWidth)
    }

    fun loadAdaptiveBanner() {
        try {
            adView?.destroy()
            val banner = AdView(activity).apply {
                adUnitId = activity.getString(R.string.admob_banner_id)
                setAdSize(computeAdaptiveAdSize())
                adListener = object : AdListener() {
                    override fun onAdLoaded() {
                        Log.d(TAG, "Banner loaded")
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        Log.w(TAG, "Banner failed to load: ${error.message}")
                    }
                }
            }
            bannerContainer.removeAllViews()
            bannerContainer.addView(
                banner,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            adView = banner
            banner.loadAd(AdRequest.Builder().build())
        } catch (e: Exception) {
            Log.e(TAG, "Banner setup error", e)
        }
    }

    fun preloadInterstitial() {
        if (isLoadingInterstitial || interstitialAd != null) return
        isLoadingInterstitial = true
        try {
            val adUnitId = activity.getString(R.string.admob_interstitial_id)
            InterstitialAd.load(
                activity,
                adUnitId,
                AdRequest.Builder().build(),
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) {
                        isLoadingInterstitial = false
                        interstitialAd = ad
                        Log.d(TAG, "Interstitial preloaded")
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        isLoadingInterstitial = false
                        interstitialAd = null
                        Log.w(TAG, "Interstitial failed to load: ${error.message}")
                    }
                }
            )
        } catch (e: Exception) {
            isLoadingInterstitial = false
            Log.e(TAG, "Interstitial load exception", e)
        }
    }

    /**
     * Shows interstitial at natural moments (e.g. after a download completes) respecting cooldown.
     */
    fun showInterstitialIfReady(force: Boolean = false, onComplete: (() -> Unit)? = null) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastInterstitialShownAt < INTERSTITIAL_COOLDOWN_MS)) {
            onComplete?.invoke()
            return
        }
        val ad = interstitialAd
        if (ad == null) {
            preloadInterstitial()
            onComplete?.invoke()
            return
        }
        interstitialAd = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                lastInterstitialShownAt = System.currentTimeMillis()
                preloadInterstitial()
                onComplete?.invoke()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                Log.w(TAG, "Interstitial failed to show: ${error.message}")
                preloadInterstitial()
                onComplete?.invoke()
            }

            override fun onAdShowedFullScreenContent() {
                lastInterstitialShownAt = System.currentTimeMillis()
            }
        }
        try {
            ad.show(activity)
        } catch (e: Exception) {
            Log.e(TAG, "Interstitial show error", e)
            preloadInterstitial()
            onComplete?.invoke()
        }
    }

    fun hasInterstitialReady(): Boolean = interstitialAd != null

    fun onPause() {
        adView?.pause()
    }

    fun onResume() {
        adView?.resume()
    }

    fun onDestroy() {
        adView?.destroy()
        adView = null
        interstitialAd = null
    }
}
