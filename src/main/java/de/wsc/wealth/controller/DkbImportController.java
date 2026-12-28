package de.wsc.wealth.controller;

import de.wsc.wealth.service.CsvImportService;
import de.wsc.wealth.service.CsvImportService.AutoImportResult;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** DKB import that takes the depot (and, if needed, the bank) from the file instead of a chosen depot. */
@Controller
@RequestMapping("/import/dkb")
public class DkbImportController {

    private final CsvImportService csvImportService;

    public DkbImportController(CsvImportService csvImportService) {
        this.csvImportService = csvImportService;
    }

    @GetMapping
    public String page() {
        return "depots/import-dkb";
    }

    @PostMapping
    public String doImport(@RequestParam MultipartFile file, RedirectAttributes ra) {
        try {
            AutoImportResult r = csvImportService.importDkbCreatingDepot(file.getInputStream());
            ra.addFlashAttribute("importResult", r.result());
            if (r.createdBank() != null) ra.addFlashAttribute("createdBank", r.createdBank());
            if (r.depotCreated()) ra.addFlashAttribute("createdDepot", r.depot().getName());
            return "redirect:/depots/" + r.depot().getId() + "/import";
        } catch (Exception e) {
            ra.addFlashAttribute("importError", e.getMessage());
            return "redirect:/import/dkb";
        }
    }
}
