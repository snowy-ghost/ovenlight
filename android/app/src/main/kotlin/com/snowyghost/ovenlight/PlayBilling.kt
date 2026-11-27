package com.snowyghost.ovenlight

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CompletableDeferred

/**
 * Google Play's billing for Pilot Light. Made only when the person opens Pilot Light or
 * Ovenlight restores (see PilotLightStore), and connected on its first request. [updated] gets
 * what Play's purchase sheet bought, on Play's thread.
 */
class PlayBilling(context: Context, private val updated: (PurchaseUpdate) -> Unit) : Billing {
    private val client = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases -> updated(update(result, purchases)) }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    /** The product as Play last described it, which its purchase sheet needs. */
    @Volatile
    private var details: ProductDetails? = null

    private val connection = SharedConnection { done ->
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) = done(result.responseCode)

            override fun onBillingServiceDisconnected() = done(BillingResponseCode.SERVICE_DISCONNECTED)
        })
    }

    /** Why Play can't be asked, or null once it's connected. */
    private suspend fun connected(): BillingProblem? {
        if (client.isReady) return null
        return connection.await().takeIf { it != BillingResponseCode.OK }?.let(::problem)
    }

    override suspend fun plans(): PlayPlans {
        connected()?.let { return PlayPlans.Failed(it) }
        val product = QueryProductDetailsParams.Product.newBuilder().setProductId(PilotLightStore.PRODUCT).setProductType(BillingClient.ProductType.SUBS).build()
        val answer = CompletableDeferred<Pair<Int, ProductDetails?>>()
        client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(listOf(product)).build()) { result, found ->
            answer.complete(result.responseCode to found.productDetailsList.firstOrNull())
        }
        val (code, details) = answer.await()
        if (code != BillingResponseCode.OK) return PlayPlans.Failed(problem(code))
        // Play answered without the product: it isn't sold to this phone's account.
        details ?: return PlayPlans.Failed(BillingProblem.NotSold)
        this.details = details
        return PilotLightPlans.answer(
            details.subscriptionOfferDetails.orEmpty().map { offer ->
                PilotLightPlans.Offer(
                    offer.basePlanId, offer.offerId, offer.offerToken,
                    offer.pricingPhases.pricingPhaseList.map { PilotLightPlans.Phase(it.formattedPrice, it.priceAmountMicros, it.billingPeriod) },
                )
            },
        )
    }

    override suspend fun purchases(): PlayPurchases {
        connected()?.let { return PlayPurchases.Failed(it) }
        val answer = CompletableDeferred<PlayPurchases>()
        // With one on account hold, which Play leaves out otherwise, so the screen can say to fix its payment.
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).includeSuspendedSubscriptions(true).build()
        client.queryPurchasesAsync(params) { result, purchases ->
            answer.complete(
                if (result.responseCode == BillingResponseCode.OK) PlayPurchases.Found(purchases.map(::purchase)) else PlayPurchases.Failed(problem(result.responseCode)),
            )
        }
        return answer.await()
    }

    override fun buy(plan: PilotLightPlan, activity: Activity?): BillingProblem? {
        val details = details ?: return BillingProblem.Failed
        activity ?: return BillingProblem.Failed
        val params = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).setOfferToken(plan.offerToken).build()
        val result = client.launchBillingFlow(activity, BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(params)).build())
        return when (result.responseCode) {
            BillingResponseCode.OK, BillingResponseCode.USER_CANCELED, BillingResponseCode.ITEM_ALREADY_OWNED -> null
            else -> problem(result.responseCode)
        }
    }

    override suspend fun acknowledge(token: String): Boolean {
        if (connected() != null) return false
        val answer = CompletableDeferred<Boolean>()
        client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()) { result ->
            answer.complete(result.responseCode == BillingResponseCode.OK)
        }
        return answer.await()
    }

    private companion object {
        fun update(result: BillingResult, purchases: List<Purchase>?): PurchaseUpdate = when (result.responseCode) {
            BillingResponseCode.OK -> PurchaseUpdate.Purchases(purchases.orEmpty().map(::purchase))
            BillingResponseCode.USER_CANCELED -> PurchaseUpdate.Canceled
            // Bought already, on this Play account: a restore finds it.
            BillingResponseCode.ITEM_ALREADY_OWNED -> PurchaseUpdate.Owned
            else -> PurchaseUpdate.Failed(problem(result.responseCode))
        }

        fun problem(code: Int) = when (code) {
            BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.FEATURE_NOT_SUPPORTED -> BillingProblem.Unavailable
            BillingResponseCode.SERVICE_UNAVAILABLE, BillingResponseCode.NETWORK_ERROR, BillingResponseCode.SERVICE_DISCONNECTED -> BillingProblem.Offline
            else -> BillingProblem.Failed
        }

        fun purchase(purchase: Purchase) = PlayPurchase(
            purchase.purchaseToken, purchase.products,
            when {
                purchase.isSuspended -> PlayPurchase.State.OnHold
                purchase.purchaseState == Purchase.PurchaseState.PURCHASED -> PlayPurchase.State.Purchased
                purchase.purchaseState == Purchase.PurchaseState.PENDING -> PlayPurchase.State.Pending
                else -> PlayPurchase.State.Other
            },
            purchase.isAcknowledged, purchase.isAutoRenewing, purchase.orderId,
        )
    }
}

/**
 * One attempt to connect at a time, which every caller meanwhile waits on, and a new one once it
 * ends. [start] begins an attempt and reports its response code, maybe more than once.
 */
internal class SharedConnection(private val start: (done: (Int) -> Unit) -> Unit) {
    private var attempt: CompletableDeferred<Int>? = null

    suspend fun await(): Int = synchronized(this) {
        attempt ?: CompletableDeferred<Int>().also { mine ->
            attempt = mine
            start { code ->
                synchronized(this) { if (attempt === mine) attempt = null }
                mine.complete(code)
            }
        }
    }.await()
}
