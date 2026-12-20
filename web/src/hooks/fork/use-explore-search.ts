import { useCallback } from "react";
import { useApiFilterArgs } from "@/hooks/use-api-filter";
import type { SearchFilter } from "@/types/search";

const arrayKeys = [
  "cameras",
  "labels",
  "sub_labels",
  "attributes",
  "recognized_license_plate",
  "zones",
  "search_type",
];
const stringKeys = ["query", "time_range", "event_id", "sort"];

// Only an explicit submission should write history. Restoring a saved URL or
// going Back must also work when the restored search has no query.
export function useExploreSearch() {
  const [searchFilter, setSearchFilter, searchSearchParams] =
    useApiFilterArgs<SearchFilter>(arrayKeys, stringKeys);
  const similaritySearch = searchSearchParams["search_type"] === "similarity";
  const searchTerm = searchFilter?.query ?? "";
  const setSearch = useCallback(
    (query: string) => {
      if (!similaritySearch && query === searchTerm) return;
      const next = { ...searchFilter };
      if (similaritySearch) {
        delete next.search_type;
        delete next.event_id;
      }
      if (query) next.query = query;
      else delete next.query;
      setSearchFilter(next);
    },
    [searchFilter, searchTerm, setSearchFilter, similaritySearch],
  );

  return {
    searchFilter,
    setSearchFilter,
    searchSearchParams,
    searchTerm,
    setSearch,
    similaritySearch,
  };
}
