package nok.core.tls;

import java.io.IOException;

/**
 * Checked failure type for the whole nok.core.tls / TLS handshake stack:
 * a malformed certificate, a bad DER length, a signature that does not
 * verify, a hostname mismatch, a record MAC that does not match, an
 * unexpected handshake message - every one of those is a TlsException.
 * Every later class in this package (Asn1, X509, TlsRecord, TlsClient, ...)
 * throws this and only this.
 *
 * Extends java.io.IOException so callers that already catch stream/socket
 * failures (nok.sys.TlsSocket, nok.sys.Http) can fold TLS failures into the
 * same catch clause and fall back to the existing bridge transport.
 *
 * There is exactly one constructor. Java 1.3 / CLDC 1.1 - the dialect this
 * whole package compiles under - has no Throwable.initCause and no
 * (message, cause) super constructors, so exception chaining does not
 * exist here. Any underlying cause must be folded into the message text
 * by the call site (typically "... : " + cause.toString()) before
 * throwing, rather than attached as a nested Throwable.
 */
public class TlsException extends IOException {

    public TlsException(String msg) {
        super(msg);
    }
}
