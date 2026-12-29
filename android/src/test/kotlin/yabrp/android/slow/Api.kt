package yabrp.android.slow

import yabrp.android.YabrpClient
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.plan.PlanRequest

// The calls of the measurement that differ between versions of the app. Another branch changes only this file.

suspend fun YabrpClient.planOf(request: PlanRequest) = plan(request)

suspend fun YabrpClient.replanOf(planId: String, request: ReplanRequest, why: String) = replan(planId, request, PlanWhy.valueOf(why))

/** Samples as the drive of this version sends them. */
suspend fun YabrpClient.liveOf(planId: String, samples: List<yabrp.shared.api.LiveSample>) = live(planId, yabrp.shared.api.LiveRequest(samples))
