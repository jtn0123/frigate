# Compatibility notes

When a change affects an existing setup, add `fork/compat/<ID>.md` alongside
its ledger row. Write a short Markdown bullet list explaining what changes for
the user and what to do when upgrading or rolling back. The generator supplies
the ID label. For example, a route change should name the replacement method,
path and request body.

Release notes collect these files from the commit being released for IDs in
the release range. Each ID appears once, in ledger order, under Compatibility.
