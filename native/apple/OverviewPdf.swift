import CoreGraphics
import CoreText
import Foundation

extension OverviewPdf {
    func render(locale: Locale) async throws -> ConnectedMedia.Copy {
        guard !pages.isEmpty, pages.allSatisfy({ $0.count <= 23 }),
              filename.hasSuffix(".pdf"), (filename as NSString).lastPathComponent == filename else {
            throw ConnectionFailure("fileUnavailable")
        }
        let output = NSMutableData()
        var bounds = CGRect(x: 0, y: 0, width: 595, height: 842)
        let heading = label(title)
        let metadata = [kCGPDFContextTitle: heading, kCGPDFContextCreator: "Canabicultarr"] as CFDictionary
        guard let consumer = CGDataConsumer(data: output),
              let context = CGContext(consumer: consumer, mediaBox: &bounds, metadata) else {
            throw ConnectionFailure("fileUnavailable")
        }
        let renderer = OverviewPage(context: context, locale: locale)
        let date = Date(timeIntervalSince1970: Double(createdAt) / 1000)
        for (index, lines) in pages.enumerated() {
            try Task.checkCancellation()
            context.beginPDFPage(nil)
            renderer.header(title: heading, site: site, date: date)
            for (row, line) in lines.enumerated() {
                renderer.draw(line, top: 108 + CGFloat(row) * 28)
            }
            renderer.footer(page: index + 1, total: pages.count)
            context.endPDFPage()
        }
        context.closePDF()
        return ConnectedMedia.Copy(name: filename, content: output as Data)
    }
}

private struct OverviewPage {
    let context: CGContext
    let locale: Locale
    private let ink = CGColor(red: 22 / 255, green: 70 / 255, blue: 56 / 255, alpha: 1)
    private let pale = CGColor(red: 0.90, green: 0.96, blue: 0.92, alpha: 1)
    private let muted = CGColor(red: 0.27, green: 0.36, blue: 0.33, alpha: 1)
    private let blue = CGColor(red: 0.15, green: 0.46, blue: 0.74, alpha: 1)
    private let green = CGColor(red: 0.16, green: 0.58, blue: 0.39, alpha: 1)
    private let orange = CGColor(red: 0.87, green: 0.45, blue: 0.13, alpha: 1)

    func header(title: String, site: String, date: Date) {
        fill(CGColor(gray: 1, alpha: 1), x: 0, top: 0, width: 595, height: 842)
        fill(ink, x: 0, top: 0, width: 595, height: 6)
        text("Canabicultarr", x: 36, baseline: 37, width: 180, size: 15, bold: true)
        text(title, x: 216, baseline: 37, width: 343, size: 13, right: true)
        text(site, x: 36, baseline: 69, width: 523, size: 22, bold: true)
        text(date.formatted(.dateTime.day().month(.wide).year().hour().minute().locale(locale)),
             x: 36, baseline: 89, width: 523, size: 11, color: muted)
    }

    func footer(page: Int, total: Int) {
        fill(pale, x: 36, top: 786, width: 523, height: 2)
        text("Canabicultarr", x: 36, baseline: 807, width: 300, size: 10, color: muted)
        text("\(page) / \(total)", x: 436, baseline: 807, width: 123, size: 10, bold: true, right: true)
    }

    func draw(_ line: OverviewPdfLine, top: CGFloat) {
        if line.kind == "legend" {
            let categories = [("activityWaterings", blue), ("maintenance", green), ("activityTransitions", orange)]
            for (index, category) in categories.enumerated() {
                let x = 46 + CGFloat(index) * 168
                fill(category.1, x: x, top: top + 10, width: 8, height: 8)
                text(label(category.0), x: x + 14, baseline: top + 18, width: 150, size: 10, color: muted)
            }
            return
        }
        let translated = line.label.isEmpty ? "" : label(line.label)
        if line.kind == "trend" {
            text(translated, x: 46, baseline: top + 18, width: 142, size: 11)
            trend(line.bars, top: top)
            return
        }
        let heading = line.kind == "heading"
        let day = line.kind == "day"
        let chart = day || line.kind == "bar"
        if heading {
            fill(pale, x: 36, top: top + 1, width: 523, height: 26)
        } else {
            fill(pale, x: 46, top: top + 27, width: 503, height: 0.7)
        }
        let name: String
        switch line.kind {
        case "heading": name = [translated, line.name].filter { !$0.isEmpty }.joined(separator: " · ")
        case "reading": name = [line.name, translated].filter { !$0.isEmpty }.joined(separator: " · ")
        default: name = translated.isEmpty ? line.name : translated
        }
        text(day ? ActivityDay.title(day: name, locale: locale) : name,
             x: 46, baseline: top + 18, width: chart ? 190 : (line.value.isEmpty ? 503 : 343),
             size: heading ? 12 : 11, bold: heading)
        if chart {
            let palette = day ? [blue, green, orange] : [green]
            var x: CGFloat = 246
            fill(pale, x: x, top: top + 10, width: 166, height: 8)
            for (units, color) in zip(line.bars, palette) {
                let width = min(412 - x, 166 * CGFloat(max(0, units)) / 1000)
                fill(color, x: x, top: top + 10, width: width, height: 8)
                x += width
            }
        }
        let value = line.value.components(separatedBy: " / ").map(localizedNumber).joined(separator: " / ")
        text(value, x: 422, baseline: top + 18, width: 127, size: 11, bold: true, right: true)
    }

    private func trend(_ values: [Int], top: CGFloat) {
        guard !values.isEmpty else { return }
        let frame = CGRect(x: 199, y: 842 - top - 24, width: 350, height: 20)
        context.setFillColor(pale)
        context.fill(frame)
        context.setStrokeColor(green)
        context.setLineWidth(1.6)
        context.setLineJoin(.round)
        context.setLineCap(.round)
        for (index, value) in values.enumerated() {
            let x = values.count == 1 ? frame.midX : frame.minX + frame.width * CGFloat(index) / CGFloat(values.count - 1)
            let y = frame.minY + frame.height * CGFloat(min(1000, max(0, value))) / 1000
            let point = CGPoint(x: x, y: y)
            if values.count == 1 {
                context.setFillColor(green)
                context.fillEllipse(in: CGRect(x: x - 2, y: y - 2, width: 4, height: 4))
            } else if index == 0 {
                context.move(to: point)
            } else {
                context.addLine(to: point)
            }
        }
        context.strokePath()
    }

    private func localizedNumber(_ source: String) -> String {
        guard source.range(of: #"^-?[0-9]+(?:\.[0-9]+)?$"#, options: .regularExpression) != nil,
              let number = Decimal(string: source, locale: Locale(identifier: "en_US_POSIX")) else { return source }
        let places = source.firstIndex(of: ".").map { source.distance(from: $0, to: source.endIndex) - 1 } ?? 0
        return number.formatted(.number.precision(.fractionLength(places)).locale(locale))
    }

    private func fill(_ color: CGColor, x: CGFloat, top: CGFloat, width: CGFloat, height: CGFloat) {
        context.setFillColor(color)
        context.fill(CGRect(x: x, y: 842 - top - height, width: width, height: height))
    }

    private func text(_ value: String, x: CGFloat, baseline: CGFloat, width: CGFloat, size: CGFloat,
                      bold: Bool = false, right: Bool = false, color: CGColor? = nil) {
        guard !value.isEmpty else { return }
        let font = CTFontCreateWithName((bold ? "HelveticaNeue-Bold" : "HelveticaNeue") as CFString, size, nil)
        let attributes: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): color ?? ink,
        ]
        let text = value.split(whereSeparator: \.isNewline).joined(separator: " ")
        let source = NSAttributedString(string: text, attributes: attributes)
        var line = CTLineCreateWithAttributedString(source)
        if CTLineGetTypographicBounds(line, nil, nil, nil) > width {
            // A CoreText truncation token is visible but missing from copied PDF text.
            let suffix = NSAttributedString(string: "…", attributes: attributes)
            let available = width - CTLineGetTypographicBounds(CTLineCreateWithAttributedString(suffix), nil, nil, nil)
            let length = CTTypesetterSuggestClusterBreak(CTTypesetterCreateWithAttributedString(source), 0, available)
            let shortened = NSMutableAttributedString(attributedString: source.attributedSubstring(from: NSRange(location: 0, length: length)))
            shortened.append(suffix)
            line = CTLineCreateWithAttributedString(shortened)
        }
        let offset = right ? CTLineGetPenOffsetForFlush(line, 1, width) : 0
        context.textPosition = CGPoint(x: x + offset, y: 842 - baseline)
        CTLineDraw(line, context)
    }
}
