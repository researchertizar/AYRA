package com.aira.mobile

import android.content.Context
import com.aira.mobile.brain.ModelTransferManager

/**
 * Process-wide singleton container so MainActivity, AssistHudActivity,
 * WakeWordService, and OverlayHudService all share one orchestrator,
 * one SQLite helper, one LLM engine, and one persistent model transfer manager.
 */
object AiraRuntime {
    @Volatile
    private var orchestratorInstance: AiraOrchestrator? = null

    @Volatile
    private var transfersInstance: ModelTransferManager? = null

    fun orchestrator(context: Context): AiraOrchestrator =
        orchestratorInstance ?: synchronized(this) {
            orchestratorInstance ?: AiraOrchestrator(context.applicationContext).also {
                orchestratorInstance = it
            }
        }

    fun transfers(context: Context): ModelTransferManager =
        transfersInstance ?: synchronized(this) {
            val app = context.applicationContext
            transfersInstance ?: ModelTransferManager(app, orchestrator(app).llm.modelsDir()).also {
                transfersInstance = it
            }
        }
}
