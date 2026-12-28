from __future__ import annotations

from PySide6.QtCore import (
    QAbstractAnimation,
    QEasingCurve,
    QParallelAnimationGroup,
    QPoint,
    QPropertyAnimation,
    QRectF,
    Qt,
    Signal,
)
from PySide6.QtGui import QColor, QCursor, QGuiApplication, QLinearGradient, QPainter, QPen
from PySide6.QtWidgets import QHBoxLayout, QLabel, QLineEdit, QPushButton, QVBoxLayout, QWidget

from .widgets import JarvisOrbWidget, VoiceWaveformBar


class JarvisHudOverlay(QWidget):
    """Frameless Spotlight/Raycast-style frosted obsidian HUD with spring-like slide+fade."""

    prompt_submitted = Signal(str)
    orb_clicked = Signal()
    live_toggled = Signal(bool)
    expand_requested = Signal()
    dismissed = Signal()

    def __init__(self, parent: QWidget | None = None):
        super().__init__(parent)
        self.setWindowFlags(
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.Tool
        )
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setFixedSize(620, 108)

        root = QHBoxLayout(self)
        root.setContentsMargins(16, 12, 16, 12)
        root.setSpacing(14)

        self.orb = JarvisOrbWidget(size=60, parent=self)
        self.orb.clicked.connect(self.orb_clicked.emit)
        root.addWidget(self.orb)

        center = QVBoxLayout()
        center.setSpacing(4)
        top_row = QHBoxLayout()
        top_row.setSpacing(8)
        self.status_label = QLabel("AIRA · Ready")
        self.status_label.setStyleSheet("color:#9ca3b5;font-size:8.5pt;font-weight:600;background:transparent;")
        top_row.addWidget(self.status_label, 1)
        self.state_pill = QLabel("READY")
        self.state_pill.setStyleSheet(
            "color:#38bdf8;background:rgba(56,189,248,0.12);border:1px solid rgba(56,189,248,0.38);"
            "border-radius:7px;padding:1px 7px;font-size:7.2pt;font-weight:700;letter-spacing:0.6px;"
        )
        top_row.addWidget(self.state_pill)
        self.waveform = VoiceWaveformBar(bars=16, parent=self)
        self.waveform.setFixedWidth(96)
        top_row.addWidget(self.waveform)
        center.addLayout(top_row)

        self.input = QLineEdit()
        self.input.setPlaceholderText("Ask AIRA anything…  (Enter to send · Esc to close)")
        self.input.setStyleSheet(
            "QLineEdit { background:transparent; color:#f4f6fa; border:0; "
            "border-bottom:1px solid #262b38; padding:4px 2px; font-size:11pt; }"
            "QLineEdit:focus { border-bottom:1.5px solid #60a5fa; }"
        )
        self.input.returnPressed.connect(self._submit)
        center.addWidget(self.input)

        self.reply_label = QLabel("Click the orb for Live Talk or type a command.")
        self.reply_label.setStyleSheet("color:#7d8596;font-size:8.5pt;background:transparent;")
        self.reply_label.setWordWrap(False)
        center.addWidget(self.reply_label)
        root.addLayout(center, 1)

        actions = QVBoxLayout()
        actions.setSpacing(6)
        self.live_button = QPushButton("Live")
        self.live_button.setCheckable(True)
        self.live_button.setMinimumWidth(86)
        self.live_button.setStyleSheet(
            "QPushButton { background:#1c202c; color:#e2e8f0; border:1px solid #2c3242; "
            "border-radius:14px; padding:5px 10px; font-weight:600; font-size:8.5pt; }"
            "QPushButton:checked { background:#10382d; color:#34d399; border-color:#1f6f58; }"
            "QPushButton:hover { background:#252a38; }"
        )
        self.live_button.clicked.connect(lambda checked: self.live_toggled.emit(bool(checked)))
        actions.addWidget(self.live_button)

        expand_btn = QPushButton("Open")
        expand_btn.setMinimumWidth(86)
        expand_btn.setStyleSheet(
            "QPushButton { background:transparent; color:#8f97a8; border:1px solid #252936; "
            "border-radius:14px; padding:5px 10px; font-size:8.3pt; }"
            "QPushButton:hover { background:#1a1e29; color:#f4f6fa; }"
        )
        expand_btn.clicked.connect(self.expand_requested.emit)
        actions.addWidget(expand_btn)
        root.addLayout(actions)

        self._anim_group: QParallelAnimationGroup | None = None

    def _submit(self) -> None:
        text = self.input.text().strip()
        if not text:
            return
        self.input.clear()
        self.prompt_submitted.emit(text)

    def _target_pos(self) -> QPoint:
        screen = QGuiApplication.screenAt(QCursor.pos()) or QGuiApplication.primaryScreen()
        if screen is not None:
            geom = screen.availableGeometry()
            x = geom.x() + (geom.width() - self.width()) // 2
            y = geom.y() + geom.height() - self.height() - 34
            return QPoint(x, y)
        return self.pos()

    def summon(self) -> None:
        end_pos = self._target_pos()
        start_pos = QPoint(end_pos.x(), end_pos.y() + 18)
        self.move(start_pos)
        self.setWindowOpacity(0.0)
        self.show()
        self.raise_()
        self.activateWindow()
        self.input.setFocus()

        if self._anim_group is not None:
            self._anim_group.stop()
        group = QParallelAnimationGroup(self)
        fade = QPropertyAnimation(self, b"windowOpacity")
        fade.setDuration(210)
        fade.setStartValue(0.0)
        fade.setEndValue(0.98)
        fade.setEasingCurve(QEasingCurve.Type.OutCubic)
        slide = QPropertyAnimation(self, b"pos")
        slide.setDuration(230)
        slide.setStartValue(start_pos)
        slide.setEndValue(end_pos)
        slide.setEasingCurve(QEasingCurve.Type.OutCubic)
        group.addAnimation(fade)
        group.addAnimation(slide)
        group.finished.connect(lambda: setattr(self, "_anim_group", None))
        self._anim_group = group
        group.start(QAbstractAnimation.DeletionPolicy.DeleteWhenStopped)

    def dismiss_animated(self) -> None:
        if not self.isVisible():
            return
        if self._anim_group is not None:
            self._anim_group.stop()
        start_pos = self.pos()
        end_pos = QPoint(start_pos.x(), start_pos.y() + 14)
        group = QParallelAnimationGroup(self)
        fade = QPropertyAnimation(self, b"windowOpacity")
        fade.setDuration(150)
        fade.setStartValue(self.windowOpacity())
        fade.setEndValue(0.0)
        fade.setEasingCurve(QEasingCurve.Type.InCubic)
        slide = QPropertyAnimation(self, b"pos")
        slide.setDuration(150)
        slide.setStartValue(start_pos)
        slide.setEndValue(end_pos)
        slide.setEasingCurve(QEasingCurve.Type.InCubic)
        group.addAnimation(fade)
        group.addAnimation(slide)
        group.finished.connect(self._finish_dismiss)
        self._anim_group = group
        group.start(QAbstractAnimation.DeletionPolicy.DeleteWhenStopped)

    def _finish_dismiss(self) -> None:
        self._anim_group = None
        self.hide()
        self.dismissed.emit()

    def toggle_hud(self) -> None:
        if self.isVisible():
            self.dismiss_animated()
        else:
            self.summon()

    def set_visual_state(self, state: str, status_text: str = "") -> None:
        self.orb.set_state(state)
        self.waveform.set_mode(state if state in {"listening", "speaking"} else "idle")
        if status_text:
            self.status_label.setText(status_text[:60])
        pill_map = {
            "listening": ("LISTENING", "#34d399", "rgba(52,211,153,0.14)", "rgba(52,211,153,0.42)"),
            "speaking": ("SPEAKING", "#a78bfa", "rgba(167,139,250,0.14)", "rgba(167,139,250,0.42)"),
            "thinking": ("THINKING", "#fbbf24", "rgba(251,191,36,0.14)", "rgba(251,191,36,0.42)"),
            "error": ("ALERT", "#f87171", "rgba(248,113,113,0.14)", "rgba(248,113,113,0.42)"),
        }
        label, fg, bg, border = pill_map.get(
            state, ("READY", "#38bdf8", "rgba(56,189,248,0.12)", "rgba(56,189,248,0.38)")
        )
        self.state_pill.setText(label)
        self.state_pill.setStyleSheet(
            f"color:{fg};background:{bg};border:1px solid {border};"
            "border-radius:7px;padding:1px 7px;font-size:7.2pt;font-weight:700;letter-spacing:0.6px;"
        )

    def set_audio_level(self, level: float) -> None:
        self.orb.set_audio_level(level)
        self.waveform.set_level(level)

    def set_reply(self, text: str) -> None:
        one_line = " ".join(text.split())
        self.reply_label.setText(one_line[:110] + ("…" if len(one_line) > 110 else ""))

    def keyPressEvent(self, event) -> None:
        if event.key() == Qt.Key.Key_Escape:
            self.dismiss_animated()
            return
        super().keyPressEvent(event)

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        rect = QRectF(1.0, 1.0, self.width() - 2.0, self.height() - 2.0)

        # Frosted obsidian capsule surface
        bg = QLinearGradient(0, 0, 0, self.height())
        bg.setColorAt(0.0, QColor(14, 18, 28, 246))
        bg.setColorAt(1.0, QColor(8, 10, 16, 252))
        p.setBrush(bg)
        p.setPen(QPen(QColor(56, 189, 248, 56), 1.0))
        p.drawRoundedRect(rect, 24, 24)

        # Subtle top-edge arc-reactor rim glow
        rim = QLinearGradient(48, 0, self.width() - 48, 0)
        rim.setColorAt(0.0, QColor(56, 189, 248, 0))
        rim.setColorAt(0.5, QColor(56, 189, 248, 70))
        rim.setColorAt(1.0, QColor(56, 189, 248, 0))
        p.setPen(QPen(rim, 1.5))
        p.drawLine(48, 1, self.width() - 48, 1)

        # Subtle top-edge glass sheen
        sheen = QLinearGradient(0, 2, 0, 22)
        sheen.setColorAt(0.0, QColor(255, 255, 255, 18))
        sheen.setColorAt(1.0, QColor(255, 255, 255, 0))
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(sheen)
        p.drawRoundedRect(QRectF(2.0, 2.0, self.width() - 4.0, 20.0), 22, 22)

        # Precision corner targeting ticks (8px L-brackets)
        p.setPen(QPen(QColor(56, 189, 248, 95), 1.4))
        t = 8
        m = 10
        w, h = self.width(), self.height()
        # Top-left
        p.drawLine(m, m + t, m, m)
        p.drawLine(m, m, m + t, m)
        # Top-right
        p.drawLine(w - m - t, m, w - m, m)
        p.drawLine(w - m, m, w - m, m + t)
        # Bottom-left
        p.drawLine(m, h - m - t, m, h - m)
        p.drawLine(m, h - m, m + t, h - m)
        # Bottom-right
        p.drawLine(w - m - t, h - m, w - m, h - m)
        p.drawLine(w - m, h - m - t, w - m, h - m)
        p.end()
