import { renderHook } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { expect, it } from "vitest";
import type { SearchFilter } from "@/types/search";
import { useApiFilterArgs } from "../use-api-filter";

it.each(["0", "false", "red, blue"])(
  "keeps query %s and the entire time range as strings alongside list and numeric filters",
  (query) => {
    const params = new URLSearchParams({
      query,
      time_range: "08:00,12:00",
      cameras: "101,102",
      has_clip: "0",
    });
    const { result } = renderHook(
      () =>
        useApiFilterArgs<SearchFilter>(["cameras"], ["query", "time_range"]),
      {
        wrapper: ({ children }) => (
          <MemoryRouter initialEntries={[`/explore?${params}`]}>
            {children}
          </MemoryRouter>
        ),
      },
    );

    expect(result.current[0]).toEqual({
      query,
      time_range: "08:00,12:00",
      cameras: ["101", "102"],
      has_clip: 0,
    });
    expect(result.current[2]).toEqual(Object.fromEntries(params));
  },
);
