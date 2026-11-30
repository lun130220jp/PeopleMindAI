# Optional extra CA certificates

Place additional PEM-encoded CA certificates (`*.crt`) here when the build or
runtime network uses a TLS-inspecting corporate proxy. Every `*.crt` file in this
directory is installed into the container trust store at build time.

`*.crt` files are ignored by Git. An empty directory is the normal case.
