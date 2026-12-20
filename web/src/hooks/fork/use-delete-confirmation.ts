import { useCallback, useEffect, useState } from "react";

export function useDeleteConfirmation(onDelete: () => void | Promise<void>) {
  const [deleteDialogOpen, setDeleteDialogOpen] = useState(false);
  const [shiftHeld, setShiftHeld] = useState(false);

  // This state is only a hint. A keyup can be lost when switching windows.
  useEffect(() => {
    const update = (event: KeyboardEvent) => setShiftHeld(event.shiftKey);
    const clear = () => setShiftHeld(false);
    window.addEventListener("keydown", update);
    window.addEventListener("keyup", update);
    window.addEventListener("blur", clear);
    return () => {
      window.removeEventListener("keydown", update);
      window.removeEventListener("keyup", update);
      window.removeEventListener("blur", clear);
    };
  }, []);

  const handleDelete = useCallback(
    ({ shiftKey }: { shiftKey: boolean }) => {
      if (shiftKey) {
        void onDelete();
      } else {
        setDeleteDialogOpen(true);
      }
    },
    [onDelete],
  );

  return { deleteDialogOpen, setDeleteDialogOpen, shiftHeld, handleDelete };
}
