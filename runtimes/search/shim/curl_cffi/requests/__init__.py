# SPDX-License-Identifier: Apache-2.0
from . import exceptions  # noqa: F401


def __getattr__(name):  # Response and AsyncSession live in the package root; resolved late to avoid a cycle
    import curl_cffi
    if name in ("Response", "AsyncSession", "Headers", "Request"):
        return getattr(curl_cffi, name)
    raise AttributeError(name)
