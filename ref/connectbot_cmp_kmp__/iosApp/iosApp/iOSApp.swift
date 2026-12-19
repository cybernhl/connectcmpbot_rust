import SwiftUI
// import UIKit
import common

// @UIApplicationMain
// class AppDelegate: UIResponder, UIApplicationDelegate {
//
// 	var window: UIWindow?
//
// 	func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
// 		window = UIWindow(frame: UIScreen.main.bounds)
// 		let mainViewController = MainViewControllerKt.MainViewController() // 获取 Compose UI 的视图控制器
// 		window?.rootViewController = mainViewController
// 		window?.makeKeyAndVisible()
// 		return true
// 	}
// }

@main
struct iOSApp: App {
	var body: some Scene {
		WindowGroup {
			ComposeWrapperView()
				.ignoresSafeArea()
				// .ignoresSafeArea(.all)
		}
	}
}

struct ComposeWrapperView: UIViewControllerRepresentable {
	func makeUIViewController(context: Context) -> UIViewController {
		MainViewControllerKt.MainViewController()
	}

	func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}