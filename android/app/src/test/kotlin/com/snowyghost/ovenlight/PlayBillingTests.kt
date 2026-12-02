package com.snowyghost.ovenlight

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.Purchase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Play's answers as PlayBilling reads them, built from Play's own Purchase and BillingResult. */
@RunWith(AndroidJUnit4::class)
class PlayBillingTests {
    private fun result(code: Int) = BillingResult.newBuilder().setResponseCode(code).build()

    /** A purchase as Play's JSON has it: purchaseState 0 is purchased and 4 pending. */
    private fun purchase(token: String, state: Int, order: String?, acknowledged: Boolean, suspended: Boolean = false, time: Long? = null) = Purchase(
        """{${order?.let { "\"orderId\":\"$it\"," } ?: ""}${time?.let { "\"purchaseTime\":$it," } ?: ""}"packageName":"com.snowyghost.ovenlight","productIds":["${PilotLightStore.PRODUCT}"],""" +
            """"purchaseState":$state,"purchaseToken":"$token","acknowledged":$acknowledged,"autoRenewing":true,"suspended":$suspended}""",
        "",
    )

    /**
     * Android only: Play Billing's purchases read as Ovenlight's: a suspended one is on hold
     * whatever its state, a pending one has no order, one with no purchase time has none, and
     * the sheet's answers read as theirs.
     */
    @Test
    fun testPlaysAnswersReadAsOvenlightsPurchasesAndProblems() {
        val product = listOf(PilotLightStore.PRODUCT)
        assertEquals(
            PurchaseUpdate.Purchases(
                listOf(
                    PlayPurchase("t1", product, PlayPurchase.State.Purchased, acknowledged = false, autoRenewing = true, order = "GPA.1", time = 1_800_000_000_000),
                    PlayPurchase("t2", product, PlayPurchase.State.Pending, acknowledged = false, autoRenewing = true),
                    PlayPurchase("t3", product, PlayPurchase.State.OnHold, acknowledged = true, autoRenewing = true, order = "GPA.3"),
                ),
            ),
            PlayBilling.update(
                result(BillingResponseCode.OK),
                listOf(purchase("t1", 0, "GPA.1", acknowledged = false, time = 1_800_000_000_000), purchase("t2", 4, null, acknowledged = false), purchase("t3", 0, "GPA.3", acknowledged = true, suspended = true)),
            ),
        )
        assertEquals(PurchaseUpdate.Purchases(emptyList()), PlayBilling.update(result(BillingResponseCode.OK), null))
        assertEquals(PurchaseUpdate.Canceled, PlayBilling.update(result(BillingResponseCode.USER_CANCELED), null))
        assertEquals(PurchaseUpdate.Owned, PlayBilling.update(result(BillingResponseCode.ITEM_ALREADY_OWNED), null))
        for ((code, problem) in listOf(
            BillingResponseCode.BILLING_UNAVAILABLE to BillingProblem.Unavailable,
            BillingResponseCode.FEATURE_NOT_SUPPORTED to BillingProblem.Unavailable,
            BillingResponseCode.SERVICE_UNAVAILABLE to BillingProblem.Offline,
            BillingResponseCode.NETWORK_ERROR to BillingProblem.Offline,
            BillingResponseCode.SERVICE_DISCONNECTED to BillingProblem.Failed,
            BillingResponseCode.ERROR to BillingProblem.Failed,
        )) {
            assertEquals("$code", PurchaseUpdate.Failed(problem), PlayBilling.update(result(code), null))
        }
    }
}
