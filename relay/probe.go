package relay

// Probe comprueba que se llega a la web del router por su túnel: abre un canal hasta ella y lo
// cierra. Dropbear solo confirma el canal cuando ya conectó con la web del router (si no contesta,
// lo rechaza), así que basta para saber que el camino funciona de punta a punta.
//
// No habla TLS con el router a propósito: el relay no ve el contenido ni lo necesita. Quien
// comprueba el certificado del router es el teléfono.
func (s *Server) Probe(router string) error {
	ch, err := s.dialRouter(router)
	if err != nil {
		return err
	}
	return ch.Close()
}
