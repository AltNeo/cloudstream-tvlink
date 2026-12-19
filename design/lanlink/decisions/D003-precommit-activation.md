# D003 · Pre-commit activation

The owner decided that a prepared pre-commit shim stays inactive until both staged privacy and budget checks are green in the repository. The partial checker explicitly reports inactive readiness. The same green commit declares staged privacy and budget readiness and activates the prepared shim. Readiness query errors fail closed. Before that commit, inspect the complete staged diff and run a privacy grep for every commit. Cover the inactive and active states in the setup fixtures.
