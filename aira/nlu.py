from __future__ import annotations

import difflib
import re
from dataclasses import dataclass, field
from typing import Any

from .skills import parse_duration_seconds
from .tools import AppEntry

_ORDINALS: dict[str, int] = {
    "first": 0, "1st": 0, "1": 0, "one": 0,
    "second": 1, "2nd": 1, "2": 1, "two": 1,
    "third": 2, "3rd": 2, "3": 2, "three": 2,
    "fourth": 3, "4th": 3, "4": 3, "four": 3,
    "fifth": 4, "5th": 4, "5": 4, "five": 4,
    "sixth": 5, "6th": 5, "6": 5, "six": 5,
    "seventh": 6, "7th": 6, "7": 6, "seven": 6,
    "eighth": 7, "8th": 7, "8": 7, "eight": 7,
    "last": -1,
}
_ORDINAL_GROUP = (
    "first|1st|1|one|second|2nd|2|two|third|3rd|3|three|fourth|4th|4|four|"
    "fifth|5th|5|five|sixth|6th|6|six|seventh|7th|7|seven|eighth|8th|8|eight|last"
)

_CLOSING_PHRASES = frozenset({
    "bye", "goodbye", "good bye", "good night", "goodnight", "see you",
    "that's all", "thats all", "nothing else", "all done", "we're done",
    "thanks bye", "thank you bye", "never mind", "nevermind", "stand by",
    "standby", "go to sleep", "dismiss", "cancel",
})

_STOP_SPEAKING_RE = re.compile(
    r"^(?:stop (?:talking|speaking)|be quiet|shut up|quiet please|hush)\.?$",
    re.IGNORECASE,
)

_VOLUME_UP_NATURAL_RE = re.compile(
    r"^(?:louder|turn it up(?: a bit| more)?|raise(?: the)? volume|volume louder|increase(?: the)? volume|it'?s too quiet)\.?$",
    re.IGNORECASE,
)
_VOLUME_DOWN_NATURAL_RE = re.compile(
    r"^(?:quieter|softer|turn it down(?: a bit| more)?|lower(?: the)? volume|decrease(?: the)? volume|make it quieter|it'?s too loud)\.?$",
    re.IGNORECASE,
)
_MEDIA_NATURAL_RE = re.compile(
    r"^(?:pause|resume|play)(?: the)? (?:music|song|video|track|audio|playback)\.?$",
    re.IGNORECASE,
)

_VITALS_RE = re.compile(
    r"(?:"
    r"\b(?:my|the|laptop|pc|computer|system)\s+(?:battery|power level|ram|memory|cpu|vitals|disk space|storage)\b"
    r"|\b(?:battery (?:level|percent|percentage|status|life)|check (?:my )?battery|is (?:my )?(?:laptop|pc|battery) charging|am i charging)\b"
    r"|\b(?:memory usage|free memory|cpu usage|ram usage|system status|system vitals|disk space left|storage left)\b"
    r"|\bhow'?s my (?:laptop|pc|computer|system)\b"
    r")",
    re.IGNORECASE,
)

_TIMER_SET_RE = re.compile(
    r"^(?:set (?:a )?timer(?: for)?|timer for|remind me in)\s+(.+)$",
    re.IGNORECASE,
)
_TIMER_LIST_RE = re.compile(
    r"^(?:list|show|check|what are my|any active)\s+timers?\.?$",
    re.IGNORECASE,
)
_TIMER_CANCEL_RE = re.compile(
    r"^(?:cancel|stop|clear|delete)\s+(?:the |my |all )?timers?\.?$",
    re.IGNORECASE,
)

_FOLLOWUP_OPEN_RE = re.compile(
    rf"^(?:just )?(?:open|launch|start|pick|choose|select)?\s*(?:the\s+)?(?:number\s+|#)?({_ORDINAL_GROUP})(?:\s+one)?\.?$",
    re.IGNORECASE,
)
_FOLLOWUP_READ_RE = re.compile(
    rf"^(read|summari[sz]e)\s+(?:it|that|that file|that document|(?:the\s+)?(?:number\s+|#)?({_ORDINAL_GROUP})(?:\s+one)?)\.?$",
    re.IGNORECASE,
)
_FOLLOWUP_UNDO_RE = re.compile(r"^undo\s+(?:that|it)\.?$", re.IGNORECASE)


@dataclass
class DialogueContext:
    """Short-term conversational state for natural follow-up and pronoun resolution."""

    last_ambiguous_apps: list[str] = field(default_factory=list)
    last_search_results: list[str] = field(default_factory=list)
    last_document_path: str = ""


@dataclass(frozen=True)
class ParsedIntent:
    kind: str
    arguments: dict[str, Any] = field(default_factory=dict)


def is_closing_phrase(text: str) -> bool:
    clean = " ".join(re.sub(r"[.!?,]+", " ", text.strip().casefold()).split())
    while True:
        updated = re.sub(r"^(?:okay|ok|alright|hey|aira|ayra|ira)\s+", "", clean).strip()
        if updated == clean:
            break
        clean = updated
    return clean in _CLOSING_PHRASES


def parse_natural_intent(command: str, ctx: DialogueContext) -> ParsedIntent | None:
    """Fast, zero-dependency local NLU for natural phrasings, vitals, timers, and follow-ups."""
    clean = command.strip()
    if not clean:
        return None
    low = clean.casefold()

    if _STOP_SPEAKING_RE.match(low):
        return ParsedIntent("stop_speaking")

    if _VOLUME_UP_NATURAL_RE.match(low):
        return ParsedIntent("windows_action", {"action": "volume_up"})
    if _VOLUME_DOWN_NATURAL_RE.match(low):
        return ParsedIntent("windows_action", {"action": "volume_down"})
    if _MEDIA_NATURAL_RE.match(low):
        return ParsedIntent("windows_action", {"action": "media_play_pause"})

    # Follow-up resolution for recent search results or ambiguous app lists
    if _FOLLOWUP_UNDO_RE.match(low):
        return ParsedIntent("undo_last")

    read_match = _FOLLOWUP_READ_RE.match(clean)
    if read_match:
        verb = read_match.group(1).casefold()
        ordinal_word = read_match.group(2)
        target_path: str | None = None
        if ordinal_word:
            idx = _ORDINALS[ordinal_word.casefold()]
            if ctx.last_search_results and -len(ctx.last_search_results) <= idx < len(ctx.last_search_results):
                target_path = ctx.last_search_results[idx]
        elif ctx.last_document_path:
            target_path = ctx.last_document_path
        elif len(ctx.last_search_results) == 1:
            target_path = ctx.last_search_results[0]
        if target_path:
            return ParsedIntent("document_followup", {"path": target_path, "summarize": verb.startswith("summari")})

    open_match = _FOLLOWUP_OPEN_RE.match(clean)
    if open_match:
        idx = _ORDINALS[open_match.group(1).casefold()]
        if ctx.last_ambiguous_apps and -len(ctx.last_ambiguous_apps) <= idx < len(ctx.last_ambiguous_apps):
            return ParsedIntent("launch_app", {"query": ctx.last_ambiguous_apps[idx]})
        if ctx.last_search_results and -len(ctx.last_search_results) <= idx < len(ctx.last_search_results):
            return ParsedIntent("document_followup", {"path": ctx.last_search_results[idx], "summarize": False})

    # Timers & reminders (parse duration strictly from the time clause, never from the reminder label)
    timer_match = _TIMER_SET_RE.match(clean)
    if timer_match:
        body = timer_match.group(1).strip()
        split_label = re.split(r"\s+\b(?:to|for|called|named|about)\b\s+", body, maxsplit=1, flags=re.IGNORECASE)
        duration_part = split_label[0]
        label = split_label[1].strip(" .!?") if len(split_label) > 1 and split_label[1].strip(" .!?") else "Timer"
        seconds = parse_duration_seconds(duration_part)
        if seconds is None and len(split_label) > 1:
            seconds = parse_duration_seconds(body)
        if seconds is not None:
            return ParsedIntent("timer_set", {"seconds": seconds, "label": label})
    if _TIMER_LIST_RE.match(low):
        return ParsedIntent("timer_list")
    if _TIMER_CANCEL_RE.match(low):
        return ParsedIntent("timer_cancel", {"all": "all" in low})

    # Laptop / system vitals (avoid hijacking explicit file/search/cloud/memory requests)
    if (
        _VITALS_RE.search(low)
        and not re.match(
            r"^(?:find|search|read|summari[sz]e|open|launch|remember|ask cloud|ask openai|ask online|search the web|research online|look up online|create|rename|move|locate|look for)\b",
            low,
        )
    ):
        return ParsedIntent("system_vitals")

    return None


def fuzzy_match_apps(query: str, entries: list[AppEntry]) -> list[AppEntry]:
    """Match an app query using exact, space-insensitive, substring, and typo-tolerant matching."""
    needle = " ".join(query.casefold().split())
    if not needle:
        return []
    compact_needle = needle.replace(" ", "")
    exact = [
        app for app in entries
        if " ".join(app.name.casefold().split()) == needle
        or app.name.casefold().replace(" ", "") == compact_needle
    ]
    if exact:
        return exact
    substr = [
        app for app in entries
        if needle in app.name.casefold()
        or (len(compact_needle) >= 4 and compact_needle in app.name.casefold().replace(" ", ""))
    ]
    if substr:
        return substr
    name_map = {app.name.casefold(): app for app in entries}
    close = difflib.get_close_matches(needle, list(name_map.keys()), n=3, cutoff=0.72)
    return [name_map[name] for name in close]
