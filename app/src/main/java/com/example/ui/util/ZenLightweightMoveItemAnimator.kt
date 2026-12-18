package com.example.ui.util

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.ViewPropertyAnimator
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator

/**
 * Ultra-lightweight, zero-glitches RecyclerView ItemAnimator tuned for low-end TVs
 * (Amlogic S805Y4 / ARM Mali-450 / 1GB DDR4 RAM) as well as mobile portrait/landscape:
 * - Zero LAYER_TYPE_HARDWARE allocations (no Mali-450 FBO stalls).
 * - Adds and changes finish immediately (zero flicker on reloads or renames).
 * - Removals use a crisp Apple fade+scale exit (160ms ease-out).
 * - Remaining items smoothly glide into their new positions using the precomputed
 *   Apple spring LUT (240ms, zero trig calls per frame).
 */
class ZenLightweightMoveItemAnimator : SimpleItemAnimator() {

    private val pendingRemovals = ArrayList<RecyclerView.ViewHolder>(4)
    private val pendingMoves = ArrayList<MoveInfo>(12)
    private val activeRemoveAnims = HashMap<RecyclerView.ViewHolder, ActiveAnim>(4)
    private val activeMoveAnims = HashMap<RecyclerView.ViewHolder, ActiveAnim>(12)

    private class MoveInfo(
        val holder: RecyclerView.ViewHolder,
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int
    )

    private class ActiveAnim(
        val vpa: ViewPropertyAnimator?,
        val zeroScale: ZenMotion.ZeroScaleAnimHandle?
    ) {
        var finished = false
        fun cancel() {
            vpa?.setListener(null)
            vpa?.cancel()
            zeroScale?.cancel()
        }
    }

    init {
        supportsChangeAnimations = false
        removeDuration = REMOVE_DURATION_MS
        moveDuration = MOVE_DURATION_MS
        addDuration = 0L
        changeDuration = 0L
    }

    override fun animateAdd(holder: RecyclerView.ViewHolder): Boolean {
        resetView(holder.itemView)
        dispatchAddFinished(holder)
        return false
    }

    override fun animateChange(
        oldHolder: RecyclerView.ViewHolder,
        newHolder: RecyclerView.ViewHolder?,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int
    ): Boolean {
        if (oldHolder === newHolder) {
            return animateMove(oldHolder, fromX, fromY, toX, toY)
        }
        resetView(oldHolder.itemView)
        dispatchChangeFinished(oldHolder, true)
        if (newHolder != null) {
            resetView(newHolder.itemView)
            dispatchChangeFinished(newHolder, false)
        }
        return false
    }

    override fun animateRemove(holder: RecyclerView.ViewHolder): Boolean {
        cancelActiveFor(holder)
        pendingRemovals.add(holder)
        return true
    }

    override fun animateMove(
        holder: RecyclerView.ViewHolder,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int
    ): Boolean {
        val view = holder.itemView
        val deltaX = (toX - fromX) - view.translationX
        val deltaY = (toY - fromY) - view.translationY
        cancelActiveFor(holder)
        if (deltaX == 0f && deltaY == 0f) {
            dispatchMoveFinished(holder)
            return false
        }
        if (deltaX != 0f) view.translationX = -deltaX
        if (deltaY != 0f) view.translationY = -deltaY
        pendingMoves.add(MoveInfo(holder, fromX, fromY, toX, toY))
        return true
    }

    override fun runPendingAnimations() {
        val removalsExist = pendingRemovals.isNotEmpty()
        val movesExist = pendingMoves.isNotEmpty()
        if (!removalsExist && !movesExist) return

        val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()

        if (removalsExist) {
            val batch = ArrayList(pendingRemovals)
            pendingRemovals.clear()
            for (i in 0 until batch.size) {
                startRemoveAnimation(batch[i], animatorsEnabled)
            }
        }

        if (movesExist) {
            val batch = ArrayList(pendingMoves)
            pendingMoves.clear()
            for (i in 0 until batch.size) {
                startMoveAnimation(batch[i], animatorsEnabled)
            }
        }
    }

    private fun startRemoveAnimation(holder: RecyclerView.ViewHolder, animatorsEnabled: Boolean) {
        val view = holder.itemView
        dispatchRemoveStarting(holder)
        if (animatorsEnabled) {
            val anim = view.animate()
            val record = ActiveAnim(anim, null)
            activeRemoveAnims[holder] = record
            val finish = {
                if (!record.finished) {
                    record.finished = true
                    anim.setListener(null)
                    activeRemoveAnims.remove(holder)
                    resetView(view)
                    dispatchRemoveFinished(holder)
                    dispatchFinishedWhenDone()
                }
            }
            anim.setDuration(REMOVE_DURATION_MS)
                .setStartDelay(0L)
                .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                .alpha(0f)
                .scaleX(REMOVE_END_SCALE)
                .scaleY(REMOVE_END_SCALE)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) = finish()
                    override fun onAnimationEnd(animation: Animator) = finish()
                })
                .start()
        } else {
            val startAlpha = view.alpha
            val startScaleX = view.scaleX
            val startScaleY = view.scaleY
            var recordRef: ActiveAnim? = null
            val finish = {
                val rec = recordRef
                if (rec != null && !rec.finished) {
                    rec.finished = true
                    activeRemoveAnims.remove(holder)
                    resetView(view)
                    dispatchRemoveFinished(holder)
                    dispatchFinishedWhenDone()
                }
            }
            val handle = ZenMotion.animateZeroScale(
                durationMs = REMOVE_DURATION_MS,
                interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.alpha = startAlpha * (1f - p)
                    view.scaleX = startScaleX + (REMOVE_END_SCALE - startScaleX) * p
                    view.scaleY = startScaleY + (REMOVE_END_SCALE - startScaleY) * p
                },
                onEnd = { finish() },
                onCancel = { finish() }
            )
            recordRef = ActiveAnim(null, handle)
            activeRemoveAnims[holder] = recordRef
        }
    }

    private fun startMoveAnimation(moveInfo: MoveInfo, animatorsEnabled: Boolean) {
        val holder = moveInfo.holder
        val view = holder.itemView
        val startX = view.translationX
        val startY = view.translationY
        dispatchMoveStarting(holder)

        if (animatorsEnabled) {
            val anim = view.animate()
            val record = ActiveAnim(anim, null)
            activeMoveAnims[holder] = record
            val finish = {
                if (!record.finished) {
                    record.finished = true
                    anim.setListener(null)
                    activeMoveAnims.remove(holder)
                    view.translationX = 0f
                    view.translationY = 0f
                    dispatchMoveFinished(holder)
                    dispatchFinishedWhenDone()
                }
            }
            anim.setDuration(MOVE_DURATION_MS)
                .setStartDelay(MOVE_START_DELAY_MS)
                .setInterpolator(ZenMotion.SPRING_APPLE_GLIDE_INTERPOLATOR)
                .translationX(0f)
                .translationY(0f)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) = finish()
                    override fun onAnimationEnd(animation: Animator) = finish()
                })
                .start()
        } else {
            var recordRef: ActiveAnim? = null
            val finish = {
                val rec = recordRef
                if (rec != null && !rec.finished) {
                    rec.finished = true
                    activeMoveAnims.remove(holder)
                    view.translationX = 0f
                    view.translationY = 0f
                    dispatchMoveFinished(holder)
                    dispatchFinishedWhenDone()
                }
            }
            val handle = ZenMotion.animateZeroScale(
                durationMs = MOVE_DURATION_MS,
                interpolator = ZenMotion.SPRING_APPLE_GLIDE_INTERPOLATOR,
                startDelayMs = MOVE_START_DELAY_MS,
                onUpdate = { _, p ->
                    view.translationX = startX * (1f - p)
                    view.translationY = startY * (1f - p)
                },
                onEnd = { finish() },
                onCancel = { finish() }
            )
            recordRef = ActiveAnim(null, handle)
            activeMoveAnims[holder] = recordRef
        }
    }

    private fun cancelActiveFor(item: RecyclerView.ViewHolder) {
        val remAnim = activeRemoveAnims.remove(item)
        if (remAnim != null) {
            remAnim.finished = true
            remAnim.cancel()
            resetView(item.itemView)
            dispatchRemoveFinished(item)
        }
        val moveAnim = activeMoveAnims.remove(item)
        if (moveAnim != null) {
            moveAnim.finished = true
            moveAnim.cancel()
            item.itemView.translationX = 0f
            item.itemView.translationY = 0f
            dispatchMoveFinished(item)
        }
        if (pendingRemovals.remove(item)) {
            resetView(item.itemView)
            dispatchRemoveFinished(item)
        }
        for (i in pendingMoves.size - 1 downTo 0) {
            if (pendingMoves[i].holder === item) {
                pendingMoves.removeAt(i)
                item.itemView.translationX = 0f
                item.itemView.translationY = 0f
                dispatchMoveFinished(item)
            }
        }
    }

    override fun endAnimation(item: RecyclerView.ViewHolder) {
        cancelActiveFor(item)
        dispatchFinishedWhenDone()
    }

    override fun endAnimations() {
        for (i in pendingRemovals.size - 1 downTo 0) {
            val h = pendingRemovals.removeAt(i)
            resetView(h.itemView)
            dispatchRemoveFinished(h)
        }
        for (i in pendingMoves.size - 1 downTo 0) {
            val m = pendingMoves.removeAt(i)
            m.holder.itemView.translationX = 0f
            m.holder.itemView.translationY = 0f
            dispatchMoveFinished(m.holder)
        }
        if (activeRemoveAnims.isNotEmpty()) {
            val entries = ArrayList(activeRemoveAnims.entries)
            activeRemoveAnims.clear()
            for (e in entries) {
                e.value.finished = true
                e.value.cancel()
                resetView(e.key.itemView)
                dispatchRemoveFinished(e.key)
            }
        }
        if (activeMoveAnims.isNotEmpty()) {
            val entries = ArrayList(activeMoveAnims.entries)
            activeMoveAnims.clear()
            for (e in entries) {
                e.value.finished = true
                e.value.cancel()
                e.key.itemView.translationX = 0f
                e.key.itemView.translationY = 0f
                dispatchMoveFinished(e.key)
            }
        }
        dispatchAnimationsFinished()
    }

    override fun isRunning(): Boolean {
        return pendingRemovals.isNotEmpty() ||
            pendingMoves.isNotEmpty() ||
            activeRemoveAnims.isNotEmpty() ||
            activeMoveAnims.isNotEmpty()
    }

    private fun dispatchFinishedWhenDone() {
        if (!isRunning) {
            dispatchAnimationsFinished()
        }
    }

    private fun resetView(view: View) {
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
    }

    companion object {
        const val REMOVE_DURATION_MS = 160L
        const val MOVE_DURATION_MS = 240L
        private const val MOVE_START_DELAY_MS = 40L
        private const val REMOVE_END_SCALE = 0.92f
    }
}
