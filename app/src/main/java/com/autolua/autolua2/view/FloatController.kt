package com.autolua.autolua2.view

interface FloatController {
  enum class State {
    IDLE,
    STARTING,
    RUNNING,
    PAUSED,
    ERROR
  }

  enum class Action {
    START_OR_STOP,
    PAUSE_OR_RESUME,
    CONFIG,
    LOG,
    HIDE
  }

  fun isShowing(): Boolean
  fun show()
  fun reShow()
  fun hide()
  fun hideAll()
  fun setPosition(x: Int, y: Int)
  fun setDock(side: String, yRatio: Float)
  fun resetPosition()
  fun updateState(state: State)
  fun setStatusText(text: String)
  fun hideHud()
  fun showLogWindow()
  fun hideLogWindow()
  fun clearLogs()
  fun setBadge(count: Int)
  fun expandMenu()
  fun collapseMenu()
  fun setDebugConnected(connected: Boolean)
  fun setClickListener(listener: (state: State) -> Unit)
  fun setActionListener(listener: (action: Action, state: State) -> Unit)
}
