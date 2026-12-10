# Reserved ledger IDs

One file per reserved ID, named `<ID>.md`, holding a single summary line.

When closing a reserved item, add its table row at `fork/ledger/<ID>.md` and
delete `fork/ledger/reserved/<ID>.md` in the same commit.

Keep this file in place so git preserves the directory even when zero IDs are
reserved. `fork/scripts/ledger.py` ignores `README.md` and dotfiles here.
