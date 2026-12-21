# SPDX-License-Identifier: Apache-2.0
"""The exception names SearXNG catches, with the same family tree as curl_cffi's."""


class RequestException(OSError):
    def __init__(self, msg="", code=0, response=None, *args, **kwargs):
        super().__init__(msg)
        self.code, self.response = code, response


class HTTPError(RequestException): pass
class ConnectionError(RequestException): pass  # noqa: A001
class DNSError(ConnectionError): pass
class ProxyError(ConnectionError): pass
class SSLError(ConnectionError): pass
class CertificateVerifyError(SSLError): pass
class Timeout(RequestException): pass
class ConnectTimeout(ConnectionError, Timeout): pass
class ReadTimeout(Timeout): pass
class IncompleteRead(HTTPError): pass
class TooManyRedirects(RequestException): pass
class StreamConsumedError(RequestException, TypeError): pass
class InvalidURL(RequestException, ValueError): pass
