package com.live.lang.anchor

import com.live.lang.model.Anchor
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.ImageIcon
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

class AnchorListCellRenderer : DefaultListCellRenderer() {
    private val nameLabel = JLabel()
    private val detailsLabel = JLabel()
    private val itemPanel = JPanel(BorderLayout(8, 0))
    private val textPanel = JPanel()
    private val statusDotPanel: StatusDotPanel

    private var currentImageCache: Map<String, ImageIcon> = emptyMap()

    init {
        statusDotPanel = StatusDotPanel()
        textPanel.layout = BoxLayout(textPanel, BoxLayout.Y_AXIS)
        nameLabel.font = Font(Font.SANS_SERIF,
          Font.BOLD, 12)
        detailsLabel.font = Font(Font.SANS_SERIF,Font.PLAIN, 18)
        detailsLabel.foreground = Color.DARK_GRAY
        textPanel.add(nameLabel)
        textPanel.add(detailsLabel)
        textPanel.isOpaque = false

        itemPanel.add(statusDotPanel, BorderLayout.WEST)
        itemPanel.add(textPanel, BorderLayout.CENTER)
        itemPanel.border = EmptyBorder(8, 8, 8, 8)
        itemPanel.isOpaque = true
    }

    fun setImageCacheSnapshot(cache: Map<String, ImageIcon>) {
        println("Renderer: setImageCacheSnapshot called with cache size: ${cache.size}") // 調試
        this.currentImageCache = cache
    }

    override fun getListCellRendererComponent(
        list: JList<*>,
        value: Any?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean
    ): Component {
        (value as? Anchor)?.let { anchor ->
            nameLabel.text = anchor.nic
            detailsLabel.text = "${anchor.jump.getStreamType()} ${anchor.pfid}"
            statusDotPanel.anchorImage = currentImageCache[anchor.img]
            statusDotPanel.livingStatus = anchor.living
            val icon = currentImageCache[anchor.img]
            println("Renderer: For anchor ${anchor.nic}, img URL ${anchor.img}, icon is null: ${icon == null}") // 調試
            statusDotPanel.anchorImage = icon // 將獲取到的 icon (可能為 null) 設置給 StatusDotPanel
            statusDotPanel.livingStatus = anchor.living
            // 根據是否選中設置顏色
            val fgColor = if (isSelected) list.selectionForeground else list.foreground
            val bgColor = if (isSelected) list.selectionBackground else list.background
            val detailFgColor = if (isSelected) list.selectionForeground.darker() else Color.DARK_GRAY

            itemPanel.background = bgColor
            nameLabel.foreground = fgColor
            detailsLabel.foreground = detailFgColor

        } ?: run {
            // --- value 不是 Anchor 類型，或者 value 為 null ---
            // (value as? Anchor) 返回 null 時執行 run 塊
            nameLabel.text = value?.toString() ?: "Unknown Data" // 如果 value 也為 null，顯示 "Unknown Data"
            detailsLabel.text = ""

            statusDotPanel.anchorImage = null
            statusDotPanel.livingStatus = 0

            // 根據是否選中設置顏色
            val fgColor = if (isSelected) list.selectionForeground else list.foreground
            val bgColor = if (isSelected) list.selectionBackground else list.background

            itemPanel.background = bgColor
            nameLabel.foreground = fgColor
            // detailsLabel 在此情況下為空，顏色設置可以省略或設為與 nameLabel 一致
        }

        // itemPanel.isEnabled = list.isEnabled // 通常由 JList 處理，可以省略

        return itemPanel
    }

    private class StatusDotPanel : JPanel() {
        var anchorImage: ImageIcon? = null
        var livingStatus: Int = 0 // 0 or 1
        private val dotDiameter = 10
        private val dotOffset = 3 // 點距離邊角的偏移

        init {
            isOpaque = false // 我們將自己繪製背景（如果需要）或讓圖片填充
            preferredSize = Dimension(60, 60) // 與 Compose Image 一致
            // border = BorderFactory.createLineBorder(Color.LIGHT_GRAY) // 外邊框
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2d = g as Graphics2D
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            // 繪製圖片
            if (anchorImage != null) {
                // 將圖片繪製在 JPanel 的中央或按需縮放
                // 這裡我們直接繪製，假設圖片已經是合適的大小 (60x60)
                g2d.drawImage(anchorImage!!.image, 0, 0, width, height, this)
            } else {
                // 繪製佔位符背景和文本
                g2d.color = Color(230, 230, 230)
                g2d.fillRect(0, 0, width, height)
                g2d.color = Color.GRAY
                g2d.font = Font(Font.SANS_SERIF,
                    Font.ITALIC, 12)
                val fm = g2d.fontMetrics
                val str = "No Img"
                val strWidth = fm.stringWidth(str)
                val strHeight = fm.ascent
                g2d.drawString(str, (width - strWidth) / 2, (height + strHeight) / 2 - 2)
            }
            // 繪製外邊框 (如果需要)
            g2d.color = Color.LIGHT_GRAY
            g2d.drawRect(0,0, width-1, height-1)


            // 繪製狀態點
            val dotColor = if (livingStatus == 1) Color.GREEN else Color.RED
            g2d.color = dotColor
            g2d.fillOval(
                width - dotDiameter - dotOffset, // x 坐標 (右上角)
                dotOffset,                       // y 坐標
                dotDiameter,
                dotDiameter
            )
            // 可選：為點添加一個小邊框
            g2d.color = Color.WHITE // 或 Color.BLACK.brighter()
            g2d.drawOval(width - dotDiameter - dotOffset, dotOffset, dotDiameter, dotDiameter)
        }
    }
}
