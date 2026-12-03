import "@testing-library/jest-dom/vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import type { FrigateConfig } from "@/types/frigateConfig";
import CreateRoleDialog from "../CreateRoleDialog";

// E47 (upstream #25064): role names are matched without regard to case, so a
// new role cannot differ from an existing one only by letter case

vi.mock("react-i18next", async (importOriginal) => ({
  ...(await importOriginal<typeof import("react-i18next")>()),
  useTranslation: () => ({
    i18n: { language: "en" },
    t: (key: string) => key,
  }),
}));

const asConfig = (value: unknown) => value as FrigateConfig;

function roleInput() {
  render(
    <CreateRoleDialog
      show
      config={asConfig({
        cameras: { front: {} },
        auth: { roles: { Garage: ["front"] } },
      })}
      onCreate={vi.fn()}
      onCancel={vi.fn()}
    />,
  );
  return screen.getByPlaceholderText("roles.dialog.form.role.placeholder");
}

it("rejects a role that matches an existing one in another case", async () => {
  fireEvent.change(roleInput(), { target: { value: "garage" } });

  expect(
    await screen.findByText("roles.dialog.form.role.roleExists"),
  ).toBeInTheDocument();
});

it("accepts a new role name", async () => {
  const input = roleInput();
  fireEvent.change(input, { target: { value: "patio" } });

  await waitFor(() => expect(input).toHaveValue("patio"));
  expect(
    screen.queryByText("roles.dialog.form.role.roleExists"),
  ).not.toBeInTheDocument();
});
