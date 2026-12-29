# Dev Info

Run with restart, Postgres via Testcontainers & optionally mock inference:
```
./sbta ~Test/runReload
# to use local zio-http-mcp, zio-mavencentral or zio-http-guard checkouts, list them
# (e.g. ../zio-http-mcp) in the gitignored .local-deps
```

Run with restart, prod config:
```
./sbta ~runReload
```
