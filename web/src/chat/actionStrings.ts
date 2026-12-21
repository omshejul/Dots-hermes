import { strings } from "../i18n";

export const a = strings({
  en: {
    browse: "Search this chat", keyword: "Keyword", date: "Filter by date", messages: "Messages", media: "Media", links: "Links", files: "Files",
    pin: "Pin", unpin: "Unpin", star: "Star", unstar: "Unstar", pinned: "Pinned", starred: "Starred",
    reply: "Reply", original: "Original message", jump: "Go to message", missing: "Original message unavailable",
    noResults: "No matching messages", earlier: "Search earlier messages", preview: "Preview", reset: "Clear filters",
    select: "Select", selected: (n: number) => `${n} selected`, copyFailed: "Couldn’t copy. Allow clipboard access and try again.",
    actions: "Message actions", regenerate: "Regenerate", continue: "Continue", removeReaction: "Remove reaction",
    reactionFailed: "Couldn’t save reaction", retry: "Retry", discard: "Dismiss failed upload",
    uploadFailed: "Upload not confirmed", invalidFile: "Choose a nonempty file up to 20 MB.", longCaption: "Shorten the caption to send this file.",
    you: "You", removeFile: "Remove attachment", cancelReply: "Cancel reply", newest: "Latest messages",
  },
  fr: {
    browse: "Rechercher dans ce chat", keyword: "Mot-clé", date: "Filtrer par date", messages: "Messages", media: "Médias", links: "Liens", files: "Fichiers",
    pin: "Épingler", unpin: "Désépingler", star: "Ajouter aux favoris", unstar: "Retirer des favoris", pinned: "Épinglés", starred: "Favoris",
    reply: "Répondre", original: "Message d’origine", jump: "Voir le message", missing: "Message d’origine indisponible",
    noResults: "Aucun message correspondant", earlier: "Rechercher plus loin", preview: "Aperçu", reset: "Effacer les filtres",
    select: "Sélectionner", selected: (n: number) => `${n} en sélection`, copyFailed: "Autorise l’accès au presse-papiers et réessaie.",
    actions: "Actions du message", regenerate: "Régénérer", continue: "Continuer", removeReaction: "Retirer la réaction",
    reactionFailed: "Réaction non enregistrée", retry: "Réessayer", discard: "Fermer l’envoi en échec",
    uploadFailed: "Envoi non confirmé", invalidFile: "Choisis un fichier non vide de 20 Mo maximum.", longCaption: "Raccourcis la légende pour envoyer ce fichier.",
    you: "Toi", removeFile: "Retirer la pièce jointe", cancelReply: "Annuler la réponse", newest: "Derniers messages",
  },
});
