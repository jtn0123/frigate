"""Optional scheduling and contact sheets for single-runner Ollama hosts."""

import io
import math
import threading
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

from PIL import Image, ImageDraw

from frigate.const import CONFIG_DIR

ENABLE_FILE = Path(CONFIG_DIR, ".fork", "serial-ollama")


class DescriptionQueue:
    """One in-flight description per worker with bounded priority waiting."""

    def __init__(self, limit: int = 8, wait: float = 480) -> None:
        self._condition = threading.Condition()
        self._active = False
        self._pending: list[tuple[bool, float, object]] = []
        self.limit = limit
        self.wait = wait

    def _next(self, now: float) -> object:
        # A routine request waiting half its budget takes precedence over
        # later reviews. Otherwise take the oldest review before objects.
        oldest = self._pending[0]
        if now - oldest[1] >= self.wait / 2:
            return oldest[2]
        return next((item[2] for item in self._pending if item[0]), oldest[2])

    def _acquire(self, review: bool) -> bool:
        with self._condition:
            # Keep one waiting slot available for a review during bursts.
            if len(self._pending) >= self.limit - int(not review):
                return False
            ticket = (review, time.monotonic(), object())
            self._pending.append(ticket)
            self._condition.notify_all()
            try:
                while True:
                    now = time.monotonic()
                    remaining = self.wait - (now - ticket[1])
                    if remaining <= 0:
                        return False
                    if not self._active and self._next(now) is ticket[2]:
                        self._active = True
                        return True
                    self._condition.wait(remaining)
            finally:
                self._pending.remove(ticket)
                self._condition.notify_all()

    @contextmanager
    def slot(self, review: bool) -> Iterator[bool]:
        """Release the runner even on HTTP failure or malformed images."""
        acquired = self._acquire(review)
        try:
            yield acquired
        finally:
            if acquired:
                with self._condition:
                    self._active = False
                    self._condition.notify_all()


def contact_sheet(
    prompt: str, images: list[bytes], captions: list[str] | None
) -> tuple[str, list[bytes], list[str] | None]:
    """Keep every frame in order, with matching numbered caption references."""
    if len(images) < 2:
        return prompt, images, captions

    columns = math.ceil(math.sqrt(len(images)))
    rows = math.ceil(len(images) / columns)
    width, height = 896 // columns, 896 // rows
    canvas = Image.new("RGB", (columns * width, rows * height))
    draw = ImageDraw.Draw(canvas)
    notes = [
        "The attached image is a contact sheet. Read numbered frames from "
        "left to right, then top to bottom. Ignore blank padding."
    ]
    for index, data in enumerate(images):
        x, y = index % columns * width, index // columns * height
        with Image.open(io.BytesIO(data)) as frame:
            frame.thumbnail((width - 2, height - 20), Image.Resampling.LANCZOS)
            canvas.paste(
                frame.convert("RGB"),
                (x + (width - frame.width) // 2, y + (height - frame.height + 18) // 2),
            )
        draw.text((x + 3, y + 1), str(index + 1), fill="white")
        if captions and index < len(captions):
            notes.append(f"Frame {index + 1}: {captions[index]}")
    buffer = io.BytesIO()
    canvas.save(buffer, format="JPEG", quality=90)
    return prompt + "\n\n" + "\n".join(notes), [buffer.getvalue()], None
