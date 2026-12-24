"""JPEG conversion for igdm.dm.send_photo without the public-posting mixin."""

import io
import os
import stat

from PIL import Image, ImageOps


def _as_jpeg(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > 12 * 1024**2:
            raise ValueError("Invalid reply file")
        with Image.open(source, formats=("JPEG", "PNG", "WEBP")) as image:
            if image.width * image.height > 20_000_000:
                raise ValueError("Oversized image")
            output = io.BytesIO()
            ImageOps.exif_transpose(image).convert("RGB").save(output, "JPEG", quality=92)
            return output.getvalue()
