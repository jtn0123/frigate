# Ledger rows

One file per ledger row, named `<ID>.md`, holding exactly one row of the
table in `FORK.md`:

```
| ID | Area | Files | Why | Upstream PR |
```

A new ID gets a new file here and `FORK.md` is left alone, so two pull
requests never edit the same lines (I35). To update a row that is still in
`FORK.md`'s table, edit it there. Write a literal pipe inside a cell as `\|`.
For changes that affect existing setups, add a matching [`fork/compat/<ID>.md`](../compat/README.md).

`reserved/<ID>.md` holds one file per open audit ID (a single summary line) so
unrelated work does not reuse it and parallel pull requests never conflict when
closing neighboring items (I174). Check `FORK.md`, `fork/ledger/`, and
`fork/ledger/reserved/` before picking a new ID. When implementing a reserved
audit item, delete `fork/ledger/reserved/<ID>.md` in the same commit that adds
`fork/ledger/<ID>.md`; `ledger.py --check` rejects any ID that appears in both
`reserved/` and the ledger, as well as malformed reservation files.

```bash
make ledger                              # the whole ledger, sorted by ID
python3 fork/scripts/ledger.py --check   # validate the row files and reserved/
```

`fork/scripts/test_ledger.py` runs the same validation in `make check` and CI.
