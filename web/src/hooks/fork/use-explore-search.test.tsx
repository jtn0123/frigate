import { act, renderHook } from "@testing-library/react";
import { MemoryRouter, useNavigate } from "react-router-dom";
import { expect, it } from "vitest";
import { useExploreSearch } from "./use-explore-search";

function setup(url: string) {
  return renderHook(
    () => ({ ...useExploreSearch(), navigate: useNavigate() }),
    {
      wrapper: ({ children }) => (
        <MemoryRouter initialEntries={[url]}>{children}</MemoryRouter>
      ),
    },
  ).result;
}

it("restores the empty search on Back and the exact query on Forward", () => {
  const result = setup("/explore?cameras=123");
  act(() => result.current.setSearch("007, van"));
  expect(result.current.searchFilter).toEqual({
    cameras: ["123"],
    query: "007, van",
  });
  act(() => result.current.setSearch("007, van"));
  act(() => void result.current.navigate(-1));
  expect(result.current.searchTerm).toBe("");
  act(() => void result.current.navigate(1));
  expect(result.current.searchTerm).toBe("007, van");
  act(() => result.current.setSearch(""));
  expect(result.current.searchSearchParams).toEqual({ cameras: "123" });
});

it("leaves similarity mode in one step and preserves the complete time range", () => {
  const result = setup(
    "/explore?search_type=similarity&event_id=123.4-abc&time_range=08:00,12:00",
  );
  expect(result.current.similaritySearch).toBe(true);
  act(() => result.current.setSearch("red van"));
  expect(result.current.searchFilter).toEqual({
    time_range: "08:00,12:00",
    query: "red van",
  });
  act(() => void result.current.navigate(-1));
  expect(result.current.searchFilter?.event_id).toBe("123.4-abc");
  expect(result.current.similaritySearch).toBe(true);
});
