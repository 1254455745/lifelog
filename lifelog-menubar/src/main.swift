import AppKit
import Foundation

final class AppDelegate: NSObject, NSApplicationDelegate {
    var statusItem: NSStatusItem!
    var timer: Timer?
    var itemServer: NSMenuItem!
    var itemWifi: NSMenuItem!
    var itemRef: NSMenuItem!

    private func symbol(_ name: String, _ desc: String) -> NSImage? {
        let img = NSImage(systemSymbolName: name, accessibilityDescription: desc)
        img?.isTemplate = true
        return img
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        if let b = statusItem.button {
            b.image = symbol("waveform.path.ecg", "行程记录状态")
            b.toolTip = "行程记录常驻服务"
        }

        let menu = NSMenu()
        itemServer = NSMenuItem(title: "行程记录服务：检测中…", action: nil, keyEquivalent: "")
        itemWifi = NSMenuItem(title: "WiFi 设备监测：检测中…", action: nil, keyEquivalent: "")
        itemRef = NSMenuItem(title: "刷新状态", action: #selector(refresh), keyEquivalent: "r")
        itemRef.target = self
        menu.addItem(itemServer)
        menu.addItem(itemWifi)
        menu.addItem(NSMenuItem.separator())
        menu.addItem(itemRef)

        let openWeb = NSMenuItem(title: "打开电脑网页…", action: #selector(openWeb), keyEquivalent: "")
        openWeb.target = self
        menu.addItem(openWeb)

        let detail = NSMenuItem(title: "在终端查看详细状态…", action: #selector(openDetail), keyEquivalent: "")
        detail.target = self
        menu.addItem(detail)
        menu.addItem(NSMenuItem.separator())

        let quit = NSMenuItem(title: "隐藏菜单栏图标（服务继续运行）", action: #selector(quitApp), keyEquivalent: "q")
        quit.target = self
        menu.addItem(quit)

        let hint = NSMenuItem(title: "恢复显示：双击项目里的「显示菜单栏图标.command」", action: nil, keyEquivalent: "")
        hint.isEnabled = false
        menu.addItem(hint)

        statusItem.menu = menu
        refresh()
        timer = Timer.scheduledTimer(timeInterval: 5, target: self, selector: #selector(refresh), userInfo: nil, repeats: true)
    }

    @objc func refresh() {
        guard let url = URL(string: "http://127.0.0.1:8787/api/daemon") else { return }
        var req = URLRequest(url: url)
        req.timeoutInterval = 1.5
        req.cachePolicy = .reloadIgnoringLocalCacheData
        URLSession.shared.dataTask(with: req) { data, _, _ in
            var obj: [String: Any]? = nil
            if let d = data, let j = try? JSONSerialization.jsonObject(with: d) as? [String: Any] {
                obj = j
            }
            DispatchQueue.main.async { self.apply(obj) }
        }.resume()
    }

    private func apply(_ d: [String: Any]?) {
        let okImg = symbol("waveform.path.ecg", "行程记录状态")
        let warnImg = symbol("exclamationmark.triangle", "行程记录状态异常")
        guard let d = d, let s = d["server"] as? [String: Any], let up = s["uptime"] as? Int else {
            itemServer.title = "○ 行程记录服务：未运行或无法连接"
            itemWifi.title = "○ WiFi 设备监测：未知"
            statusItem.button?.image = warnImg
            statusItem.button?.toolTip = "行程记录：服务未运行，点击查看"
            return
        }
        let h = up / 3600, m = (up % 3600) / 60
        let upTxt = h > 0 ? "\(h) 小时 \(m) 分钟" : "\(m) 分钟"
        itemServer.title = "● 行程记录服务：运行中（已运行 \(upTxt)）"

        let w = d["wifi"] as? [String: Any]
        let wifiOk = (w?["ok"] as? Bool) ?? false
        if wifiOk {
            let age = (w?["age"] as? Int) ?? 0
            itemWifi.title = "● WiFi 设备监测：运行中（\(age) 秒前活跃）"
        } else {
            itemWifi.title = "● WiFi 设备监测：未运行"
        }
        statusItem.button?.image = wifiOk ? okImg : warnImg
        statusItem.button?.toolTip = "行程记录：服务运行中 · WiFi 监测" + (wifiOk ? "运行中" : "未运行")
    }

    @objc func openWeb() {
        if let u = URL(string: "http://127.0.0.1:8787/") { NSWorkspace.shared.open(u) }
    }

    @objc func openDetail() {
        let dir = "/Users/zhenan/Documents/行程记录服务"
        let u = URL(fileURLWithPath: dir + "/查看常驻服务状态.command")
        NSWorkspace.shared.open(u)
    }

    @objc func quitApp() {
        NSApp.terminate(nil)
    }
}

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.run()
