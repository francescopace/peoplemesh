-- Historical hidden profiles have no recorded reason. Keep them hidden until explicitly enabled.
ALTER TABLE mesh.mesh_node ADD COLUMN restore_searchable_on_embedding BOOLEAN NOT NULL DEFAULT false;
