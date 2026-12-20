import { FilterType, SearchFilter } from "@/types/search";
import { useCallback, useState } from "react";

// Custom hook for managing suggestions
export type UseSuggestionsType = (
  filters: SearchFilter,
  allSuggestions: { [K in keyof SearchFilter]: string[] },
) => ReturnType<typeof useSuggestions>;

// Define and export the useSuggestions hook
export default function useSuggestions(
  filters: SearchFilter,
  allSuggestions: { [K in keyof SearchFilter]: string[] },
) {
  const [suggestions, setSuggestions] = useState<string[]>([]);

  const updateSuggestions = useCallback(
    (value: string, currentFilterType: FilterType | null) => {
      if (
        currentFilterType &&
        Object.hasOwn(allSuggestions, currentFilterType)
      ) {
        const prefix = currentFilterType + ":";
        const filterValue = value.slice(
          value.lastIndexOf(prefix) + prefix.length,
        );
        const selected = filters[currentFilterType];
        const currentFilterValues: string[] = Array.isArray(selected)
          ? selected
          : [];
        setSuggestions(
          allSuggestions[currentFilterType]?.filter(
            (item) =>
              item.toLowerCase().startsWith(filterValue.toLowerCase()) &&
              !currentFilterValues.includes(item),
          ) ?? [],
        );
      } else {
        const availableFilters = Object.keys(allSuggestions).filter(
          (filter) => {
            const filterKey = filter as FilterType;
            const filterValues = filters[filterKey];
            const suggestionValues = allSuggestions[filterKey];

            if (filterValues === undefined) return true;
            if (
              Array.isArray(filterValues) &&
              Array.isArray(suggestionValues)
            ) {
              const selected: string[] = filterValues;
              return suggestionValues.some((item) => !selected.includes(item));
            }
            return false;
          },
        );
        setSuggestions(availableFilters);
      }
    },
    [filters, allSuggestions],
  );

  return {
    suggestions,
    updateSuggestions,
  };
}
