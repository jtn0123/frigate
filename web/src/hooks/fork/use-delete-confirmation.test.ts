import { act, fireEvent, renderHook } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { useDeleteConfirmation } from "./use-delete-confirmation";

it("requires confirmation after a missed Shift release", () => {
  const remove = vi.fn<() => void>();
  const { result } = renderHook(() => useDeleteConfirmation(remove));
  fireEvent.keyDown(window, { key: "Shift", shiftKey: true });
  expect(result.current.shiftHeld).toBe(true);
  act(() => result.current.handleDelete({ shiftKey: false }));
  expect(result.current.deleteDialogOpen).toBe(true);
  expect(remove).not.toHaveBeenCalled();

  fireEvent.blur(window);
  expect(result.current.shiftHeld).toBe(false);
});

it("uses Shift on the activation even without a preceding keydown", () => {
  const remove = vi.fn<() => void>();
  const { result } = renderHook(() => useDeleteConfirmation(remove));
  act(() => result.current.handleDelete({ shiftKey: true }));
  expect(remove).toHaveBeenCalledOnce();
  expect(result.current.deleteDialogOpen).toBe(false);
});
