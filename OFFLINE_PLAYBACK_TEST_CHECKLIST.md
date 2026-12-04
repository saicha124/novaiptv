# Checklist manuelle — lecture hors-ligne NovaTV

## Prérequis
- Appareil Android avec NovaTV installé.
- Compte/portal configuré et au moins un film et une série avec plusieurs épisodes.
- Réseau actif pour le téléchargement, puis mode avion pour la lecture hors-ligne.
- Espace disque suffisant (un film complet = plusieurs centaines de Mo).

## 1. Téléchargement d'un film
1. Ouvrir la fiche d'un film.
2. Vérifier que le bouton affiche « Télécharger ».
3. Appuyer sur « Télécharger ».
4. Vérifier : bouton passe à « Téléchargement… », notification de progression affichée.
5. Attendre la fin du téléchargement.
6. Vérifier : bouton passe à « Téléchargé ».
7. Rouvrir la fiche après fermeture de l'app : le bouton reste « Téléchargé ».

## 2. Lecture hors-ligne d'un film
1. Activer le mode avion.
2. Ouvrir la fiche du film téléchargé.
3. Appuyer sur « Regarder » / lecture.
4. Vérifier : la lecture démarre sans erreur réseau.
5. Vérifier : avance/retour (seek) fonctionne.
6. Vérifier : la position de reprise est sauvegardée et restaurée.

## 3. Série — épisode téléchargé
1. Ouvrir la fiche d'une série avec au moins 2 épisodes.
2. Laisser l'épisode cible par défaut (premier ou dernier lu).
3. Télécharger cet épisode.
4. Vérifier : seul cet épisode est marqué comme téléchargé (les autres restent « Télécharger »).
5. Passer en mode avion.
6. Lire l'épisode téléchargé : lecture OK.
7. Lancer l'épisode suivant (non téléchargé) : la lecture doit échouer proprement ou ne pas démarrer hors-ligne, sans crash.

## 4. URL expirée
1. Ouvrir un film dont le lien portail est à durée de vie courte.
2. Lancer le téléchargement immédiatement.
3. Si le lien expire avant la fin : vérifier qu'un message « Échec du téléchargement (lien expiré ?) » apparaît et que le bouton revient à « Télécharger ».
4. Relancer le téléchargement avec un lien frais : doit réussir.

## 5. Suppression
1. Sur une fiche avec un titre téléchargé, appuyer sur le bouton (état « Téléchargé »).
2. Vérifier : message « Téléchargement supprimé », bouton revient à « Télécharger ».
3. Passer en mode avion et tenter la lecture : doit échouer (plus de cache).
4. Vérifier qu'il n'y a pas de données orphelines bloquantes (relancer un téléchargement du même titre réussit).

## 6. Cas limites
- Téléchargement en cours : réappuyer sur le bouton affiche « Téléchargement en cours », pas de double téléchargement.
- Annulation système / arrêt de l'app pendant le téléchargement : au retour, l'état reflète la réalité (non complet = « Télécharger »).
- Lecture d'un titre téléchargé puis passage en ligne : pas de requête portail inutile, pas de relance automatique.
- Espace disque insuffisant : le téléchargement échoue sans crasher l'app.

## 7. Nettoyage
- Désinstaller/réinstaller l'app : les téléchargements précédents sont perdus (stockage privé), comportement attendu.
- Vérifier que le cache de streaming habituel (`VodCache`) reste indépendant du cache hors-ligne.
