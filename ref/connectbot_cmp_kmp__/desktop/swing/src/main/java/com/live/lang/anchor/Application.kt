package com.live.lang.anchor

import com.live.lang.di.NetworkModule
import com.live.lang.di.apiModule
import com.live.lang.di.appInfoModule
import com.live.lang.di.repositoryModule
import com.live.lang.di.viewModelModule
import com.live.lang.model.Anchor
import com.live.lang.state.AnchorListUiStateSwing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.swing.Swing
import java.awt.Color
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.ItemEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch
import org.koin.core.context.startKoin
import org.koin.java.KoinJavaComponent.inject
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.UnsupportedLookAndFeelException
import javax.swing.border.EmptyBorder
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import org.koin.core.KoinApplication // 用於手動獲取 Koin 實例
import org.koin.core.context.GlobalContext // 訪問全局 Koin 上下文
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.java.KoinJavaComponent.getKoin


private lateinit var koinApp: KoinApplication


private lateinit var viewModel: AnchorsViewModel

private lateinit var frame: JFrame
private lateinit var anchorJList: JList<Anchor>
private lateinit var listModel: DefaultListModel<Anchor>
private lateinit var statusLabel: JLabel
private lateinit var refreshButton: JButton
private lateinit var searchTextField: JTextField

private val uiScope = CoroutineScope(Dispatchers.Swing + SupervisorJob())
private var currentFetchedAnchors: List<Anchor> = emptyList()
private lateinit var anchorListCellRendererInstance: AnchorListCellRenderer

fun main() {
    koinApp = startKoin {
        printLogger()
        modules(
            appInfoModule,
            NetworkModule,
            apiModule,
            repositoryModule,
            viewModelModule,
        )
    }
    viewModel = koinApp.koin.get()
    SwingUtilities.invokeLater {
//        val viewModelInstance = koinApp.koin.get<AnchorsViewModel>()
//        Application(viewModelInstance).createAndShowGUI()
        createAndShowGUI()
        observeImageCache()
    }
}

//class Application(private val viewModel: AnchorsViewModel) {


fun createAndShowGUI() {
    // Apply a modern Look and Feel (e.g., FlatLaf)
//    try {
//        UIManager.setLookAndFeel(FlatLightLaf())
//    } catch (ex: Exception) { // Catch generic Exception as UIManager can throw various types
//        System.err.println("Warning: Failed to set FlatLightLaf LookAndFeel. Using default. Error: ${ex.message}")
//    }

    frame = JFrame("Anchor List")
    frame.defaultCloseOperation =
        JFrame.DO_NOTHING_ON_CLOSE // Manual handling of window closing
    frame.size = Dimension(400, 600) // Default size
    frame.minimumSize = Dimension(350, 500) // Minimum
    val mainPanel = JPanel(BorderLayout(10, 10)) // Gaps between components
    mainPanel.border = EmptyBorder(10, 10, 10, 10) // Padding for the main panel

    // --- Top Panel: Status/Title and Refresh Button (Inspired by AnchorListScreen's TopAppBar) ---
    val topPanel = JPanel(BorderLayout(10, 0)) // Horizontal gap for refresh button

    statusLabel = JLabel("Loading...", SwingConstants.CENTER) // Initial status
    statusLabel.font = Font(
        statusLabel.font.name,
        Font.BOLD, 16
    ) // Larger, bold font for status
    topPanel.add(statusLabel, BorderLayout.CENTER)

    refreshButton = JButton("Refresh") // Text for refresh button
    // Optional: refreshButton.icon = UIManager.getIcon("FileChooser.detailsViewIcon") // Example icon
    refreshButton.toolTipText = "Fetch the latest list of anchors"
    refreshButton.addActionListener {
        searchTextField.text = "" // Clear search on refresh
        viewModel.fetchAnchors()
    }
    val refreshButtonWrapper =
        JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)) // To align button to the right
    refreshButtonWrapper.add(refreshButton)
    topPanel.add(refreshButtonWrapper, BorderLayout.EAST)

    mainPanel.add(topPanel, BorderLayout.NORTH)

    // --- Search Panel (Inspired by potential search bar in a list screen) ---
    val searchPanel = JPanel(BorderLayout(5, 0))
    searchPanel.add(JLabel("Search:"), BorderLayout.WEST) // Search label
    searchTextField = JTextField()
    searchTextField.toolTipText = "Filter by name, PFID, or title"
    searchTextField.document.addDocumentListener(object : SimpleDocumentListener {
        override fun update(e: DocumentEvent?) { // Using your SimpleDocumentListener
            filterDisplayedAnchors(searchTextField.text)
        }
    })
    searchPanel.add(searchTextField, BorderLayout.CENTER)
    searchPanel.border = EmptyBorder(0, 0, 5, 0) // Padding below search

    // --- Center Area: Search above the List ---
    val centerContentPanel = JPanel(BorderLayout(0, 5)) // Vertical gap between search and list
    centerContentPanel.add(searchPanel, BorderLayout.NORTH)

    // --- Anchor List (Inspired by AnchorList.kt using LazyColumn) ---
    listModel = DefaultListModel()
    anchorJList = JList(listModel)
    anchorJList.selectionMode = ListSelectionModel.SINGLE_SELECTION
    anchorListCellRendererInstance = AnchorListCellRenderer()
    anchorJList.cellRenderer = anchorListCellRendererInstance // Using your custom renderer

    // Optional: Handle item click/double-click (e.g., to show details)
    anchorJList.addMouseListener(object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) {
            if (e.clickCount == 2) { // Double-click
                val index = anchorJList.locationToIndex(e.point)
                if (index >= 0) {
                    val clickedAnchor = listModel.getElementAt(index)
                    JOptionPane.showMessageDialog(
                        frame,
                        "Double clicked on: ${clickedAnchor.nic} (PFID: ${clickedAnchor.pfid})",
                        "Anchor Details",
                        JOptionPane.INFORMATION_MESSAGE
                    )
                    // Here you would typically navigate to another screen or show more details
                }
            }
        }
    })

    val scrollPane = JScrollPane(anchorJList)
    scrollPane.border = BorderFactory.createEtchedBorder() // A subtle border for the list
    centerContentPanel.add(scrollPane, BorderLayout.CENTER)

    mainPanel.add(centerContentPanel, BorderLayout.CENTER)

    // --- Frame Setup ---
    frame.contentPane.add(mainPanel)
    frame.setLocationRelativeTo(null) // Center on screen

    // Window listener for cleanup
    frame.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent?) {
            val choice = JOptionPane.showConfirmDialog(
                frame,
                "Are you sure you want to exit?",
                "Confirm Exit",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.QUESTION_MESSAGE
            )
            if (choice == JOptionPane.YES_OPTION) {
                uiScope.cancel("Application window closed by user")
                viewModel.onCleared() // Clear ViewModel resources
                frame.dispose()
                stopKoin()
                // If this is the only KoinComponent or context, you might consider stopping Koin
                // org.koin.core.context.stopKoin()
                // System.exit(0) // If it's the main app exit point
            }
        }
    })
    observeViewModelStates()
    frame.isVisible = true
}

private fun observeViewModelStates() {
    uiScope.launch { // Launched in uiScope (Dispatchers.Swing)
        viewModel.uiState.collect { state ->
            // All UI updates here are safe as they are on the EDT
            when (state) {
                is AnchorListUiStateSwing.Loading -> {
                    statusLabel.text = "Loading anchors..."
                    statusLabel.foreground =
                        UIManager.getColor("Label.foreground") // Default text color
                    refreshButton.isEnabled = false
                    searchTextField.isEnabled = false
                    listModel.clear()
                }

                is AnchorListUiStateSwing.Success -> {
                    currentFetchedAnchors = state.anchors // Store for filtering
                    statusLabel.text = "${state.anchors.size} anchors loaded"
                    statusLabel.foreground = UIManager.getColor("Label.foreground")
                    refreshButton.isEnabled = true
                    searchTextField.isEnabled = true
                    filterDisplayedAnchors(searchTextField.text) // Apply current filter
                }

                is AnchorListUiStateSwing.Empty -> {
                    currentFetchedAnchors = emptyList()
                    statusLabel.text = "No anchors found."
                    statusLabel.foreground = UIManager.getColor("Label.foreground")
                    refreshButton.isEnabled = true
                    searchTextField.isEnabled = true
                    listModel.clear() // Clear list as it's empty
                }

                is AnchorListUiStateSwing.Error -> {
                    currentFetchedAnchors = emptyList()
                    statusLabel.text = "Error: ${state.message}"
                    statusLabel.foreground = Color.RED // Error color for status
                    refreshButton.isEnabled = true
                    searchTextField.isEnabled = false // Disable search on error
                    listModel.clear()
                    JOptionPane.showMessageDialog(
                        frame,
                        state.message,
                        "Error Loading Anchors",
                        JOptionPane.ERROR_MESSAGE
                    )
                }
            }
        }
    }
}

private fun filterDisplayedAnchors(searchText: String?) {
    listModel.clear() // Clear current display
    val textToSearch = searchText?.trim()?.lowercase()

    if (textToSearch.isNullOrEmpty()) {
        currentFetchedAnchors.forEach { listModel.addElement(it) }
    } else {
        currentFetchedAnchors.filter { anchor ->
            anchor.nic.lowercase().contains(textToSearch) ||
                    anchor.pfid.toString().contains(textToSearch) ||
                    anchor.title.lowercase().contains(textToSearch)
        }.forEach { listModel.addElement(it) }
    }
}

private fun observeImageCache() {
    uiScope.launch {
        viewModel.imageCache.collect { imageMap ->
            println("Image cache updated. Size: ${imageMap.size}") // 調試信息
            // 確保 anchorListCellRendererInstance 已經初始化
            if (::anchorListCellRendererInstance.isInitialized) {
                anchorListCellRendererInstance.setImageCacheSnapshot(imageMap)
                anchorJList.repaint() // 重繪 JList
                println("setImageCacheSnapshot called and JList repainted.") // 調試信息
            } else {
                println("Warning: anchorListCellRendererInstance not initialized when image cache updated.")
            }
        }
    }
}


