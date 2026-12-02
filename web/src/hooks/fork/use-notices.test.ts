import { renderHook } from "@testing-library/react";
import axios from "axios";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { useNotices } from "../use-notices";

const mutate = vi.hoisted(() => vi.fn());
vi.mock("swr", () => ({ default: () => ({ data: [], mutate }) }));
vi.mock("@/api/ws", () => ({ useWs: () => ({ value: { payload: "" } }) }));
vi.mock("axios", () => ({ default: { post: vi.fn() } }));

describe("individual notice actions", () => {
  beforeEach(() => vi.clearAllMocks());

  it.each(["acknowledge", "mute", "unhide"] as const)(
    "sends the full ID in the body of %s",
    async (action) => {
      const id = "detector_stuck:zmq:tcp://host:5555/path/../GPU#2";
      const { result } = renderHook(() => useNotices(false));
      mutate.mockClear();
      await result.current[action](id);

      expect(axios.post).toHaveBeenCalledWith(`notices/${action}`, { id });
      expect(mutate).toHaveBeenCalledOnce();
    },
  );
});
