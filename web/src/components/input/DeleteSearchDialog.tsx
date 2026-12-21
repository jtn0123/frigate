import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from "@/components/ui/alert-dialog";
import { useTranslation } from "react-i18next";
import { buttonVariants } from "../ui/button";

type DeleteSearchDialogProps = {
  isOpen: boolean;
  onClose: () => void;
  onConfirm: () => void;
  searchName: string;
};

export function DeleteSearchDialog({
  isOpen,
  onClose,
  onConfirm,
  searchName,
}: Readonly<DeleteSearchDialogProps>) {
  const { t } = useTranslation(["components/dialog"]);
  return (
    <AlertDialog open={isOpen} onOpenChange={onClose}>
      <AlertDialogContent>
        <AlertDialogHeader>
          <AlertDialogTitle>{t("search.deleteSearch.title")}</AlertDialogTitle>
          <AlertDialogDescription>
            {t("search.deleteSearch.description", { searchName })}
          </AlertDialogDescription>
        </AlertDialogHeader>
        <AlertDialogFooter>
          <AlertDialogCancel>
            {t("button.cancel", { ns: "common" })}
          </AlertDialogCancel>
          <AlertDialogAction
            onClick={onConfirm}
            className={buttonVariants({ variant: "destructive" })}
          >
            {t("button.delete", { ns: "common" })}
          </AlertDialogAction>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}
