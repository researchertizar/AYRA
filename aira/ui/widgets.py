from __future__ import annotations

import math

from PySide6.QtCore import QPointF, QRectF, Qt, QTimer, Signal
from PySide6.QtGui import (
    QColor,
    QFont,
    QLinearGradient,
    QPainter,
    QPainterPath,
    QPen,
    QRadialGradient,
)
from PySide6.QtWidgets import QWidget


class JarvisOrbWidget(QWidget):
    """Organic liquid-light acoustic orb with smooth state blending and 0% idle-hidden CPU."""

    clicked = Signal()

    def __init__(self, size: int = 64, parent: QWidget | None = None):
        super().__init__(parent)
        self.setFixedSize(size, size)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self._state = "idle"  # idle | listening | thinking | speaking | error
        self._phase = 0.0
        self._level = 0.0
        self._target_level = 0.0
        self._timer = QTimer(self)
        self._timer.setInterval(33)  # 30 FPS calm ambient
        self._timer.timeout.connect(self._tick)

    @property
    def state(self) -> str:
        return self._state

    def set_state(self, state: str) -> None:
        if state not in {"idle", "listening", "thinking", "speaking", "error"}:
            state = "idle"
        self._state = state
        self._timer.setInterval(16 if state in {"listening", "thinking", "speaking"} else 33)
        if self.isVisible() and not self._timer.isActive():
            self._timer.start()
        self.update()

    def set_audio_level(self, level: float) -> None:
        self._target_level = max(0.0, min(1.0, float(level)))

    def showEvent(self, event) -> None:
        super().showEvent(event)
        if not self._timer.isActive():
            self._timer.start()

    def hideEvent(self, event) -> None:
        super().hideEvent(event)
        self._timer.stop()

    def mousePressEvent(self, event) -> None:
        if event.button() == Qt.MouseButton.LeftButton:
            self.clicked.emit()
        super().mousePressEvent(event)

    def _tick(self) -> None:
        speed = {"idle": 0.028, "listening": 0.085, "thinking": 0.12, "speaking": 0.095, "error": 0.02}[self._state]
        self._phase = (self._phase + speed) % (math.tau * 8)
        if self._state == "speaking":
            self._target_level = 0.34 + 0.30 * (0.5 + 0.5 * math.sin(self._phase * 2.4))
        elif self._state == "thinking":
            self._target_level = 0.28 + 0.16 * (0.5 + 0.5 * math.sin(self._phase * 1.8))
        elif self._state != "listening":
            self._target_level = 0.0
        self._level += (self._target_level - self._level) * 0.22
        self.update()

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w, h = float(self.width()), float(self.height())
        cx, cy = w / 2.0, h / 2.0
        r = min(w, h) * 0.42

        palettes = {
            "idle": (QColor("#e2e8f0"), QColor("#60a5fa"), QColor("#3b82f6")),
            "listening": (QColor("#ecfdf5"), QColor("#34d399"), QColor("#0ea5e9")),
            "thinking": (QColor("#f8fafc"), QColor("#93c5fd"), QColor("#3b82f6")),
            "speaking": (QColor("#f0f9ff"), QColor("#38bdf8"), QColor("#2563eb")),
            "error": (QColor("#fee2e2"), QColor("#f87171"), QColor("#dc2626")),
        }
        core_hi, mid_col, deep_col = palettes[self._state]
        breath = 0.5 + 0.5 * math.sin(self._phase)
        energy = self._level if self._state != "idle" else breath * 0.18

        # 1. Soft obsidian sphere base
        base_grad = QRadialGradient(cx, cy - r * 0.25, r * 1.15)
        base_grad.setColorAt(0.0, QColor(34, 39, 52, 235))
        base_grad.setColorAt(0.75, QColor(18, 20, 27, 245))
        base_grad.setColorAt(1.0, QColor(12, 13, 17, 250))
        p.setPen(QPen(QColor(255, 255, 255, 26), 1.0))
        p.setBrush(base_grad)
        p.drawEllipse(QPointF(cx, cy), r, r)

        # Clip internal liquid-light ribbons cleanly inside the glass sphere
        clip = QPainterPath()
        clip.addEllipse(QPointF(cx, cy), r - 1.2, r - 1.2)
        p.save()
        p.setClipPath(clip)

        # 2. Diffused internal aurora glow
        aura = QRadialGradient(cx, cy, r * (0.85 + 0.25 * energy))
        a1 = QColor(mid_col)
        a1.setAlpha(int(120 + 95 * energy))
        a2 = QColor(deep_col)
        a2.setAlpha(int(55 + 60 * energy))
        aura.setColorAt(0.0, a1)
        aura.setColorAt(0.6, a2)
        aura.setColorAt(1.0, QColor(0, 0, 0, 0))
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(aura)
        p.drawEllipse(QPointF(cx, cy), r, r)

        # 3. Three softly orbiting organic light ellipses (Apple Voice aesthetic)
        for idx, (col, speed_mul, alpha_base) in enumerate((
            (deep_col, 1.0, 125),
            (mid_col, -1.35, 145),
            (core_hi, 0.75, 115),
        )):
            p.save()
            p.translate(cx, cy)
            p.rotate(math.degrees(self._phase * speed_mul) + idx * 58.0)
            rx = r * (0.58 + 0.22 * energy)
            ry = r * (0.34 + 0.18 * energy)
            g = QRadialGradient(0, 0, rx)
            c = QColor(col)
            c.setAlpha(min(235, int(alpha_base + 70 * energy)))
            g.setColorAt(0.0, c)
            g.setColorAt(1.0, QColor(col.red(), col.green(), col.blue(), 0))
            p.setBrush(g)
            p.drawEllipse(QPointF(r * 0.08 * math.sin(self._phase + idx), 0), rx, ry)
            p.restore()

        # 4. Pure luminous center dot
        dot_r = r * (0.20 + 0.10 * energy)
        dot_grad = QRadialGradient(cx, cy, dot_r)
        dot_grad.setColorAt(0.0, QColor(255, 255, 255, 240))
        dot_grad.setColorAt(1.0, QColor(core_hi.red(), core_hi.green(), core_hi.blue(), 0))
        p.setBrush(dot_grad)
        p.drawEllipse(QPointF(cx, cy), dot_r, dot_r)
        p.restore()

        # 5. Subtle top glass specular highlight arc
        spec = QLinearGradient(cx, cy - r, cx, cy)
        spec.setColorAt(0.0, QColor(255, 255, 255, 72))
        spec.setColorAt(1.0, QColor(255, 255, 255, 0))
        p.setPen(QPen(spec, 1.2, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap))
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawArc(QRectF(cx - r + 1.5, cy - r + 1.5, (r - 1.5) * 2, (r - 1.5) * 2), 35 * 16, 110 * 16)
        p.end()


class VoiceWaveformBar(QWidget):
    """Minimalist smooth-interpolated audio equalizer bar (0% CPU when hidden/idle)."""

    def __init__(self, bars: int = 18, parent: QWidget | None = None):
        super().__init__(parent)
        self._bars = bars
        self._values = [0.12] * bars
        self._phase = 0.0
        self._active_mode = "idle"  # idle | listening | speaking
        self._target = 0.12
        self.setFixedHeight(18)
        self.setMinimumWidth(110)
        self._timer = QTimer(self)
        self._timer.setInterval(24)
        self._timer.timeout.connect(self._tick)

    def set_mode(self, mode: str) -> None:
        self._active_mode = mode
        if mode in {"listening", "speaking"}:
            if self.isVisible() and not self._timer.isActive():
                self._timer.start()
        else:
            self._target = 0.12
            self._timer.stop()
            self._values = [0.12] * self._bars
            self.update()

    def set_level(self, level: float) -> None:
        self._target = max(0.12, min(1.0, float(level)))

    def showEvent(self, event) -> None:
        super().showEvent(event)
        if self._active_mode in {"listening", "speaking"} and not self._timer.isActive():
            self._timer.start()

    def hideEvent(self, event) -> None:
        super().hideEvent(event)
        self._timer.stop()

    def _tick(self) -> None:
        self._phase += 0.22
        for i in range(self._bars):
            center = 1.0 - abs((i / max(1, self._bars - 1)) - 0.5) * 1.45
            wave = 0.5 + 0.5 * math.sin(self._phase + i * 0.52)
            amp = self._target if self._active_mode == "listening" else (0.34 + 0.42 * wave)
            target_h = max(0.12, min(1.0, amp * max(0.2, center) * (0.55 + 0.45 * wave)))
            self._values[i] += (target_h - self._values[i]) * 0.30
        self.update()

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w, h = float(self.width()), float(self.height())
        step = w / self._bars
        bar_w = max(2.0, step * 0.42)
        base = QColor("#34d399" if self._active_mode == "listening" else ("#60a5fa" if self._active_mode == "speaking" else "#2a2f3d"))
        p.setPen(Qt.PenStyle.NoPen)
        for i, val in enumerate(self._values):
            edge_fade = 1.0 - abs((i / max(1, self._bars - 1)) - 0.5) * 0.9
            c = QColor(base)
            c.setAlpha(int(235 * max(0.35, edge_fade)))
            p.setBrush(c)
            bh = max(2.5, h * val)
            x = i * step + (step - bar_w) / 2.0
            y = (h - bh) / 2.0
            p.drawRoundedRect(QRectF(x, y, bar_w, bh), bar_w / 2.0, bar_w / 2.0)
        p.end()


class TelemetryGaugePill(QWidget):
    """Quiet, minimalist carbon-obsidian telemetry micro-row for the sidebar footer."""

    def __init__(self, label: str, accent: str = "#60a5fa", parent: QWidget | None = None):
        super().__init__(parent)
        self._label = label
        self._accent = QColor(accent)
        self._percent = 0
        self._detail = "--"
        self.setFixedHeight(22)
        self.setMinimumWidth(160)

    def set_metric(self, percent: int | None, detail: str) -> None:
        self._percent = max(0, min(100, int(percent))) if percent is not None else 0
        self._detail = detail
        self.update()

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w = float(self.width())
        p.setPen(QColor("#7d8596"))
        f_lbl = QFont("Segoe UI", 8)
        f_lbl.setWeight(QFont.Weight.DemiBold)
        p.setFont(f_lbl)
        p.drawText(QRectF(0, 0, 44, 14), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter, self._label)

        p.setPen(QColor("#d4dae6"))
        f_val = QFont("Segoe UI", 8)
        p.setFont(f_val)
        p.drawText(QRectF(44, 0, w - 44, 14), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter, self._detail)

        # Hairline horizontal progress bar
        track = QRectF(0, 17.5, w, 2.5)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor("#202430"))
        p.drawRoundedRect(track, 1.25, 1.25)
        fill_w = max(2.5, w * (self._percent / 100.0)) if self._percent > 0 else 0.0
        if fill_w > 0:
            p.setBrush(self._accent)
            p.drawRoundedRect(QRectF(0, 17.5, fill_w, 2.5), 1.25, 1.25)
        p.end()
