import SwiftUI

// Design tokens and components. Copied, not linked:
// - workout-companion (ios/Workout/Style.swift, WatchView, ProgramView): the base. Grouped
//   lists, the watch tile, filled number badges, SF Rounded for numbers.
// - Zeron (apps/ios/Zeron/Design/Palette.swift, Cloud/CloudUI.swift): what workout-companion has no use for.
//   Capsule primary/secondary buttons, the welcome layout of the sign-in page, status colors.

extension Color {
    /// fmc.tools --color-accent and --color-on-accent (text on the accent: the site's text color).
    static let fmcAccent = Color(light: 0xFFC700, dark: 0xFFC700)
    static let fmcOnAccent = Color(light: 0x1C1C1C, dark: 0x131313)
    /// The brand yellow when it is text, a link or a control on a screen background. Light mode uses a darkened
    /// amber (5.3:1 on white, 4.8:1 on grouped background); dark mode keeps the brand yellow. Filled controls and
    /// glyphs on the watch's black screen still use `fmcAccent`.
    static let fmcAccentForeground = Color(light: 0x8A6500, dark: 0xFFC700)
    /// Disabled filled controls: a quiet fill and label that stay readable in both appearances.
    static let fmcDisabledFill = Color(light: 0xE5E5EA, dark: 0x2C2C2E)
    static let fmcDisabledText = Color(light: 0x636366, dark: 0xAEAEB2)
    // Zeron Palette.success / warning / danger
    static let fmcSuccess = Color(light: 0x15803D, dark: 0x34D399)
    static let fmcWarning = Color(light: 0xA16207, dark: 0xFACC15)
    static let fmcDanger = Color(light: 0xDC2626, dark: 0xF87171)

    init(light: UInt32, dark: UInt32) {
        func rgb(_ hex: UInt32) -> UIColor {
            UIColor(red: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255,
                    blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
        }
        self.init(uiColor: UIColor { $0.userInterfaceStyle == .dark ? rgb(dark) : rgb(light) })
    }
}

/// A filled rounded square with a symbol or a number in it: the watch tile (64pt, radius 20) and the
/// day badge (44pt, radius 14) of workout-companion.
struct Badge<Content: View>: View {
    var side: CGFloat = 44
    var filled = true
    @ViewBuilder let content: Content

    var body: some View {
        content
            .foregroundStyle(filled ? Color.fmcOnAccent : .secondary)
            .frame(width: side, height: side)
            .background(filled ? Color.fmcAccent : Color(.tertiarySystemGroupedBackground),
                        in: .rect(cornerRadius: side * 0.31, style: .continuous))
    }
}

/// A big number with its label under it. (workout-companion Metric)
struct Metric: View {
    let value: String
    let unit: LocalizedStringKey

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(value).font(.system(.title, design: .rounded, weight: .bold)).monospacedDigit()
            Text(unit).font(.subheadline).foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// Zeron's primary button: a full-width capsule in the accent (fmc.tools .kind__primary), semibold 17, 15/20 insets.
struct PrimaryButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.semibold))
            .frame(maxWidth: .infinity)
            .padding(.vertical, 15).padding(.horizontal, 20)
            .foregroundStyle(enabled ? Color.fmcOnAccent : Color.fmcDisabledText)
            .background(enabled ? Color.fmcAccent : Color.fmcDisabledFill, in: .capsule)
            .opacity(configuration.isPressed ? 0.7 : 1)
    }
}

/// Zeron's secondary button: a quiet capsule beside or under the primary one (glass on Zeron; a control fill
/// here, as the app also runs on iOS 17).
struct SecondaryButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.medium))
            .frame(maxWidth: .infinity)
            .padding(.vertical, 14).padding(.horizontal, 20)
            .foregroundStyle(enabled ? Color.primary : Color.fmcDisabledText)
            .background(enabled ? Color.primary.opacity(configuration.isPressed ? 0.15 : 0.075) : Color.fmcDisabledFill,
                        in: .capsule)
    }
}

/// A compact filled accent capsule for row actions (Get, Update, Allow): brand yellow with dark text.
struct AccentButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    @Environment(\.controlSize) private var controlSize

    func makeBody(configuration: Configuration) -> some View {
        let regular = controlSize != .small && controlSize != .mini
        configuration.label
            .font(regular ? .body.weight(.semibold) : .subheadline.weight(.semibold))
            .padding(.vertical, regular ? 8 : 5)
            .padding(.horizontal, regular ? 14 : 10)
            .foregroundStyle(enabled ? Color.fmcOnAccent : Color.fmcDisabledText)
            .background(enabled ? Color.fmcAccent : Color.fmcDisabledFill, in: .capsule)
            .opacity(configuration.isPressed ? 0.7 : 1)
    }
}

extension ButtonStyle where Self == PrimaryButtonStyle {
    static var primary: PrimaryButtonStyle { .init() }
}

extension ButtonStyle where Self == SecondaryButtonStyle {
    static var secondary: SecondaryButtonStyle { .init() }
}

extension ButtonStyle where Self == AccentButtonStyle {
    static var accent: AccentButtonStyle { .init() }
}

/// The App Store's download ring: a faint track and the accent arc; a spinner until there is a value.
struct ProgressRing: View {
    var value: Double?
    var lineWidth: CGFloat = 3
    var track: Color = Color.secondary.opacity(0.25)
    var accent: Color = .fmcAccentForeground

    var body: some View {
        if let value {
            ZStack {
                Circle().stroke(track, lineWidth: lineWidth)
                Circle().trim(from: 0, to: min(max(value, 0.02), 1))
                    .stroke(accent, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .animation(.easeOut(duration: 0.3), value: value)
            }
            .padding(lineWidth / 2)
            .accessibilityElement()
            .accessibilityLabel("Progress")
            .accessibilityValue(Text(value, format: .percent.precision(.fractionLength(0))))
        } else {
            ProgressView()
        }
    }
}
