from __future__ import annotations

import ctypes
import re
import sys
from ctypes import wintypes

_COINIT_MULTITHREADED = 0x0
_CLSCTX_INPROC_SERVER = 0x1
_RPC_E_CHANGED_MODE = -2147417850  # 0x80010106
_TREESCOPE_DESCENDANTS = 4

# Interactive/clickable UIA control type IDs (Windows UI Automation spec)
_INTERACTIVE_CONTROL_TYPES = frozenset({
    50000,  # Button
    50003,  # ComboBox
    50004,  # Edit
    50005,  # Hyperlink
    50006,  # Image (clickable thumbnails)
    50007,  # ListItem
    50011,  # MenuItem
    50019,  # TabItem
    50020,  # Text (sometimes acts as clickable heading/label)
    50024,  # TreeItem
    50029,  # DataItem
    50031,  # SplitButton
})

_ORDINAL_VISUAL_RE = re.compile(
    r"\b(?:first|second|third|fourth|fifth|1st|2nd|3rd|4th|5th|top|bottom|left|right|middle|red|blue|green|big|small|thumbnail|icon|video|short|shorts)\b",
    re.IGNORECASE,
)


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]

    @classmethod
    def from_str(cls, value: str) -> _GUID:
        parts = value.strip("{}").split("-")
        d4 = bytes.fromhex(parts[3] + parts[4])
        return cls(
            int(parts[0], 16),
            int(parts[1], 16),
            int(parts[2], 16),
            (ctypes.c_ubyte * 8)(*d4),
        )


_CLSID_CUIAutomation = _GUID.from_str("{FF48DBA4-60EF-4201-AA87-54103EEF594E}")
_IID_IUIAutomation = _GUID.from_str("{30CBE57D-D9D0-452A-AB13-7AC5AC4825EE}")


def _vtable_entry(obj_ptr: ctypes.c_void_p, index: int, restype: type, *argtypes: type):
    vtable = ctypes.cast(obj_ptr, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
    func_ptr = vtable[index]
    proto = ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *argtypes)
    return proto(func_ptr)


def _release(obj_ptr: ctypes.c_void_p | None) -> None:
    if obj_ptr and obj_ptr.value:
        try:
            release_fn = _vtable_entry(obj_ptr, 2, ctypes.c_ulong)
            release_fn(obj_ptr)
        except (OSError, ctypes.ArgumentError, ValueError):
            return


def is_visual_or_ordinal_query(query: str) -> bool:
    """Return True when the target sounds positional/visual and should go straight to Vision."""
    return bool(_ORDINAL_VISUAL_RE.search(query))


def score_element_match(query: str, name: str, control_type: int) -> float:
    """Return a [0.0..1.0] confidence score comparing user target query to a UIA element name."""
    q = " ".join(re.findall(r"[a-z0-9]+", query.casefold()))
    n = " ".join(re.findall(r"[a-z0-9]+", name.casefold()))
    if not q or not n:
        return 0.0
    if q == n:
        base = 1.0
    elif n.startswith(q) and len(q) >= 3:
        base = 0.88
    elif f" {q} " in f" {n} " and len(q) >= 4:
        base = 0.82
    else:
        q_tokens = set(q.split())
        n_tokens = set(n.split())
        if not q_tokens:
            return 0.0
        overlap = len(q_tokens & n_tokens) / len(q_tokens)
        if overlap < 1.0:
            return overlap * 0.65
        base = 0.80 if len(n_tokens) <= len(q_tokens) + 3 else 0.72
    if control_type in {50000, 50004, 50005, 50011, 50019, 50031}:
        base = min(1.0, base + 0.05)
    elif control_type == 50020:
        base -= 0.08
    return max(0.0, base)


def find_ui_element(
    hwnd: int,
    query: str,
    *,
    max_nodes: int = 700,
    min_score: float = 0.78,
) -> tuple[int, int, str] | None:
    """Locate a visible clickable UI element inside hwnd via native Win32 IUIAutomation.

    Returns (center_x, center_y, element_name) on a high-confidence match, else None.
    Zero third-party dependencies, bounded node scan (<50 ms typical).
    """
    if sys.platform != "win32" or not hwnd or not query or not query.strip():
        return None
    if max_nodes <= 0:
        return None

    ole32 = ctypes.WinDLL("ole32", use_last_error=False)
    oleaut32 = ctypes.WinDLL("oleaut32", use_last_error=False)
    ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
    ole32.CoInitializeEx.restype = ctypes.c_int32
    ole32.CoUninitialize.argtypes = []
    ole32.CoUninitialize.restype = None
    ole32.CoCreateInstance.argtypes = [
        ctypes.POINTER(_GUID),
        ctypes.c_void_p,
        ctypes.c_uint32,
        ctypes.POINTER(_GUID),
        ctypes.POINTER(ctypes.c_void_p),
    ]
    ole32.CoCreateInstance.restype = ctypes.c_int32
    oleaut32.SysFreeString.argtypes = [ctypes.c_void_p]
    oleaut32.SysFreeString.restype = None

    hr_init = ole32.CoInitializeEx(None, _COINIT_MULTITHREADED)
    should_uninit = hr_init in (0, 1)
    if not should_uninit and hr_init != _RPC_E_CHANGED_MODE:
        return None

    uia = ctypes.c_void_p()
    root_el = ctypes.c_void_p()
    cond = ctypes.c_void_p()
    array = ctypes.c_void_p()
    best: tuple[float, int, int, str] | None = None

    try:
        hr = ole32.CoCreateInstance(
            ctypes.byref(_CLSID_CUIAutomation),
            None,
            _CLSCTX_INPROC_SERVER,
            ctypes.byref(_IID_IUIAutomation),
            ctypes.byref(uia),
        )
        if hr != 0 or not uia.value:
            return None

        # IUIAutomation::ElementFromHandle (vtable 6)
        elem_from_hwnd = _vtable_entry(uia, 6, ctypes.c_int32, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))
        if elem_from_hwnd(uia, ctypes.c_void_p(hwnd), ctypes.byref(root_el)) != 0 or not root_el.value:
            return None

        # IUIAutomation::CreateTrueCondition (vtable 21)
        create_true = _vtable_entry(uia, 21, ctypes.c_int32, ctypes.POINTER(ctypes.c_void_p))
        if create_true(uia, ctypes.byref(cond)) != 0 or not cond.value:
            return None

        # IUIAutomationElement::FindAll (vtable 6)
        find_all = _vtable_entry(root_el, 6, ctypes.c_int32, ctypes.c_int, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))
        if find_all(root_el, _TREESCOPE_DESCENDANTS, cond, ctypes.byref(array)) != 0 or not array.value:
            return None

        # IUIAutomationElementArray::get_Length (vtable 3) & GetElement (vtable 4)
        get_len = _vtable_entry(array, 3, ctypes.c_int32, ctypes.POINTER(ctypes.c_int))
        get_el = _vtable_entry(array, 4, ctypes.c_int32, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p))
        length = ctypes.c_int(0)
        if get_len(array, ctypes.byref(length)) != 0 or length.value <= 0:
            return None

        limit = min(int(length.value), max_nodes)
        for idx in range(limit):
            el = ctypes.c_void_p()
            if get_el(array, idx, ctypes.byref(el)) != 0 or not el.value:
                continue
            try:
                # IUIAutomationElement::get_CurrentControlType (vtable 21)
                get_ct = _vtable_entry(el, 21, ctypes.c_int32, ctypes.POINTER(ctypes.c_int))
                ct = ctypes.c_int(0)
                if get_ct(el, ctypes.byref(ct)) != 0 or ct.value not in _INTERACTIVE_CONTROL_TYPES:
                    continue

                # IUIAutomationElement::get_CurrentName (vtable 23)
                get_name = _vtable_entry(el, 23, ctypes.c_int32, ctypes.POINTER(ctypes.c_void_p))
                bstr = ctypes.c_void_p()
                if get_name(el, ctypes.byref(bstr)) != 0 or not bstr.value:
                    continue
                try:
                    el_name = ctypes.wstring_at(bstr.value)
                finally:
                    oleaut32.SysFreeString(bstr)
                if not el_name:
                    continue

                score = score_element_match(query, el_name, ct.value)
                if score < min_score:
                    continue

                # IUIAutomationElement::get_CurrentBoundingRectangle (vtable 43)
                get_rect = _vtable_entry(el, 43, ctypes.c_int32, ctypes.POINTER(wintypes.RECT))
                rect = wintypes.RECT()
                if get_rect(el, ctypes.byref(rect)) != 0:
                    continue
                w = int(rect.right - rect.left)
                h = int(rect.bottom - rect.top)
                if w < 6 or h < 6:
                    continue
                cx = int(rect.left + w // 2)
                cy = int(rect.top + h // 2)
                if best is None or score > best[0]:
                    best = (score, cx, cy, el_name.strip()[:80])
                    if score >= 0.99:
                        break
            finally:
                _release(el)
    except Exception:  # noqa: BLE001 - UIA is strictly best-effort fast-path before Vision fallback
        return None
    finally:
        _release(array)
        _release(cond)
        _release(root_el)
        _release(uia)
        if should_uninit:
            ole32.CoUninitialize()

    if best is None:
        return None
    return (best[1], best[2], best[3])
