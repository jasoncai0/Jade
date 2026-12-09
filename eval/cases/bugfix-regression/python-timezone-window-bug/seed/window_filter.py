def filter_in_window(events: list[dict], start_iso: str, end_iso: str) -> list[str]:
    # BUG: lexical comparison breaks across UTC ('Z') and '+08:00' / '-05:00' offsets
    return [
        e["id"]
        for e in events
        if start_iso <= e["ts"] <= end_iso
    ]
