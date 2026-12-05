---
{
  "schema": "enchron.regression.rubric",
  "schemaVersion": 1,
  "id": "rubric:library-management.files-picker-import-route.o01@1",
  "title": "Files Picker Import Route",
  "criteria": [
    "The product Add Files entry opens the system file picker and Add Folder opens the system directory picker; choosing a directory and confirming imports it into the current library folder, with one library folder per source directory and one reference per playable file.",
    "The library observation contains the imported folder hierarchy and its file references; each reference resolves to an existing source path whose size and modification time match the source file, and reopening the product preserves the same folders and references."
  ],
  "negativeControls": [
    "Element existence or isHittable alone does not prove that the product received the action.",
    "A route reached only through a diagnostic injection cannot satisfy a user-path delivery criterion.",
    "A reference added through a debug channel, or a source pointed at the directory without importing, cannot satisfy the rubric."
  ]
}
---
# Files Picker Import Route

The Oracle evaluates only the bound case artifact and returns a structured result for every criterion and negative control.
