package de.wsc.wealth.controller;

import de.wsc.wealth.service.EtoroService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/etoro")
public class EtoroController {

    private final EtoroService etoroService;

    public EtoroController(EtoroService etoroService) {
        this.etoroService = etoroService;
    }

    @GetMapping
    public String page(Model model) {
        etoroService.findConfig().ifPresent(c -> model.addAttribute("config", c));
        model.addAttribute("banks", etoroService.findAllBanks());
        model.addAttribute("instruments", etoroService.findInstruments());
        model.addAttribute("assets", etoroService.findAllAssets());
        return "etoro/settings";
    }

    @PostMapping("/sync")
    public String sync(@RequestParam(required = false) String apiKey,
                       @RequestParam(required = false) String userKey,
                       @RequestParam(required = false) Long bankId,
                       @CookieValue(name = "wealth-currency", defaultValue = "EUR") String currency,
                       RedirectAttributes ra) {
        try {
            ra.addFlashAttribute("syncResult", etoroService.sync(apiKey, userKey, bankId, currency));
        } catch (Exception e) {
            ra.addFlashAttribute("syncError", e.getMessage());
        }
        return "redirect:/etoro";
    }

    @PostMapping("/instruments/{id}")
    public String assign(@PathVariable Long id, @RequestParam(required = false) Long assetId,
                         RedirectAttributes ra) {
        try {
            etoroService.assign(id, assetId);
            ra.addFlashAttribute("assigned", true);
        } catch (Exception e) {
            ra.addFlashAttribute("syncError", e.getMessage());
        }
        return "redirect:/etoro";
    }
}
