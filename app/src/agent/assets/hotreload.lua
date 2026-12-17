-- Offline MLN Lite hot-reload placeholder (no external CDN dependencies)
local root = window
root:bgColor(Color(24, 28, 36, 1))

local label = Label()
  :text("AutoLua2 UI 实时预览已就绪\n\n正在等待 AutoLua2 Studio 推送界面...")
  :textColor(Color(226, 232, 240, 1))
  :fontSize(18)
  :lines(5)
  :setTextAlignment(TextAlign.CENTER)
  :setGravity(Gravity.CENTER)
  :width(MeasurementType.MATCH_PARENT)
  :height(MeasurementType.WRAP_CONTENT)
  :marginLeft(24)
  :marginRight(24)

root:addView(label)
